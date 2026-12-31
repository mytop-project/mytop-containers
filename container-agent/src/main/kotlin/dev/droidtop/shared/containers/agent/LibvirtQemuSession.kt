package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.CompartmentResidualAuthority
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest
import dev.droidtop.shared.containers.engine.LibvirtConnection

// Keep the status list and lifecycle inspection on the same state names.
internal val libvirtDomainStates = """
    import libvirt

    DOMAIN_STATES = {
        libvirt.VIR_DOMAIN_NOSTATE: "unknown",
        libvirt.VIR_DOMAIN_RUNNING: "running",
        libvirt.VIR_DOMAIN_BLOCKED: "blocked",
        libvirt.VIR_DOMAIN_PAUSED: "paused",
        libvirt.VIR_DOMAIN_SHUTDOWN: "shutting-down",
        libvirt.VIR_DOMAIN_SHUTOFF: "shutoff",
        libvirt.VIR_DOMAIN_CRASHED: "crashed",
        libvirt.VIR_DOMAIN_PMSUSPENDED: "suspended",
    }
""".trimIndent() + "\n"

/** Uses the distro's libvirt binding and resolves domains exclusively by UUID. */
internal class LibvirtQemuSession(
    allowedId: String,
    /** The connection this VM lives on. `qemu:///system` is reached only with the user's own libvirt authorization. */
    val connection: LibvirtConnection = LibvirtConnection.SESSION,
) : ProcessLifecycleBackend(allowedId, "libvirt QEMU") {
    private val executionObserver = LibvirtExecutionObserver(allowedId, connection)

    fun observeExecution(): VmExecution? = executionObserver.observe()

    override fun inspectRuntime(): BackendInspection = inspectExecution(null)

    fun inspectExecution(expectedExecution: String?): BackendInspection =
        withRuntimeOperation({ BackendInspection(ContainerLifecycleReply.Failed(it), null) }) {
            val before = observeExecution()
            if (expectedExecution != null && before?.id != expectedExecution) {
                return@withRuntimeOperation BackendInspection(ContainerLifecycleReply.Unavailable(EXECUTION_CHANGED), null)
            }
            val inspection = super.inspectRuntime()
            val observation = inspection.observation ?: return@withRuntimeOperation inspection
            if (observation.providerDomainId == null) {
                if (observation.state == "shutoff") executionObserver.invalidateActivation()
                return@withRuntimeOperation inspection
            }
            val execution = before?.takeIf {
                it.domainId == observation.providerDomainId && observeExecution() == it
            }
            inspection.copy(observation = observation.copy(executionId = execution?.id))
        }

    override fun close() {
        super.close()
        executionObserver.close()
    }

    override fun command(request: EngineRequest.Lifecycle): ProcessBuilder = providerCommand(request.operation, emptySet())

    override fun execute(request: EngineRequest.Lifecycle): ContainerLifecycleReply {
        if (request !is EngineRequest.Stop) return super.execute(request)
        return withRuntimeOperation({ ContainerLifecycleReply.Failed(it) }) {
            confirmedShutdown(executeOperation(request))
        }
    }

    fun startWithChecks(request: EngineRequest.Start, requirements: Set<CompartmentGuarantee>): ContainerLifecycleReply =
        executeOperation(request, providerCommand(request.operation, requirements))

    override fun pause(): ContainerLifecycleReply =
        executeRuntimeOperation("pause", providerCommand("pause", emptySet()), onFailure = { code ->
            if (code == NOT_PAUSABLE_EXIT) {
                ContainerLifecycleReply.Unavailable("The enrolled VM is no longer running. Refresh its status.")
            } else {
                ContainerLifecycleReply.Failed(
                    failureWithReason("Libvirt could not pause the VM", lastProviderText, "Libvirt could not pause the enrolled VM. Check the service log and refresh its state."),
                    code,
                )
            }
        })

    override fun resume(requirements: Set<CompartmentGuarantee>): ContainerLifecycleReply =
        executeRuntimeOperation("resume", providerCommand("resume", requirements), ::activationFailure)

    fun mutateObserved(
        operation: String,
        requirements: Set<CompartmentGuarantee>,
        executionId: String,
    ): ContainerLifecycleReply = withRuntimeOperation({ ContainerLifecycleReply.Failed(it) }) {
        val observed = observeExecution()
        if (observed == null || observed.id != executionId) {
            return@withRuntimeOperation ContainerLifecycleReply.Unavailable(EXECUTION_CHANGED)
        }
        executeRuntimeOperation(operation, providerCommand(operation, requirements, observed.domainId), { code ->
            when {
                code == EXECUTION_CHANGED_EXIT -> ContainerLifecycleReply.Unavailable(EXECUTION_CHANGED)
                operation == "stop" && code == SHUTDOWN_UNCONFIRMED_EXIT -> shutdownUnconfirmed()
                operation == "stop" && code == SHUTDOWN_CRASHED_EXIT -> shutdownCrashed()
                operation == "resume" -> activationFailure(code)
                else -> ContainerLifecycleReply.Failed(
                    failureWithReason("Libvirt could not $operation the VM", lastProviderText, "Libvirt could not $operation the selected VM. Refresh its status."),
                    code,
                )
            }
        }).let { reply ->
            when (operation) {
                "stop" -> confirmedShutdown(reply)
                "force-stop" -> reply.also(::invalidateAfterStop)
                else -> reply
            }
        }
    }

    private fun invalidateAfterStop(reply: ContainerLifecycleReply) {
        if (reply is ContainerLifecycleReply.Completed) executionObserver.invalidateActivation()
    }

    private fun confirmedShutdown(reply: ContainerLifecycleReply): ContainerLifecycleReply {
        if (reply !is ContainerLifecycleReply.Completed) return reply
        invalidateAfterStop(reply)
        return reply.copy(state = "shutoff")
    }

    private fun shutdownUnconfirmed(): ContainerLifecycleReply =
        ContainerLifecycleReply.Failed("Shutdown was requested, but the VM did not confirm it stopped. Refresh its status.")

    private fun shutdownCrashed(): ContainerLifecycleReply =
        ContainerLifecycleReply.Failed("The VM crashed before a clean shutdown could be confirmed. Refresh its status.")

    fun previewDisplay(
        compartmentId: String,
        expectedExecution: String?,
    ): DisplayPreviewReply =
        withRuntimeOperation({ DisplayPreviewReply.Unavailable(it) }) {
            withObservedExecution(expectedExecution, { DisplayPreviewReply.Unavailable(it) }) { execution ->
                when (val reply = captureLibvirtDisplay(compartmentId, allowedId, execution.domainId, ::startRuntimeProcess, connection)) {
                    is DisplayPreviewReply.Captured -> reply.copy(executionId = execution.id)
                    is DisplayPreviewReply.Unavailable -> reply
                }
            }
        }

    fun previewSerial(
        compartmentId: String,
        expectedExecution: String?,
    ): SerialConsoleReply =
        withRuntimeOperation({ SerialConsoleReply.Unavailable(it) }) {
            withObservedExecution(expectedExecution, { SerialConsoleReply.Unavailable(it) }) { execution ->
                when (val reply = sampleLibvirtSerialConsole(compartmentId, allowedId, execution.domainId, ::startRuntimeProcess, connection)) {
                    is SerialConsoleReply.Captured -> reply.copy(executionId = execution.id)
                    is SerialConsoleReply.Unavailable -> reply
                }
            }
        }

    private fun <T> withObservedExecution(
        expectedExecution: String?,
        unavailable: (String) -> T,
        preview: (VmExecution) -> T,
    ): T {
        val before = observeExecution()
        if (before == null) return unavailable("Could not verify the active VM execution. Refresh its status.")
        if (expectedExecution != null && before.id != expectedExecution) return unavailable(EXECUTION_CHANGED)
        val result = preview(before)
        return if (observeExecution() == before) result else unavailable(EXECUTION_CHANGED)
    }

    private fun providerCommand(
        operation: String,
        requirements: Set<CompartmentGuarantee>,
        expectedDomainId: Int? = null,
    ): ProcessBuilder =
        ProcessBuilder(
            "/usr/bin/python3", "-I", "-c", libvirtScript(LIFECYCLE, connection), operation, allowedId,
            (CompartmentGuarantee.SEPARATE_KERNEL in requirements).toString(),
            (CompartmentGuarantee.MEDIATED_FILES in requirements).toString(),
            expectedDomainId?.toString() ?: "-",
        )

    override fun decodeObservation(output: String): RuntimeObservation? {
        val fields = output.split(' ')
        if (fields.size != 5 || !containerStateName.matches(fields[0])) return null
        val state = fields[0]
        val guarantees = when (fields[2]) {
            "full-system" -> setOf(CompartmentGuarantee.SEPARATE_KERNEL)
            "unconfirmed" -> emptySet()
            else -> return null
        }
        val residualAuthority = if (fields[3] == "unconfirmed") emptySet() else fields[3].split(',').map { exposure ->
            when (exposure) {
                "host-filesystem" -> CompartmentResidualAuthority.HOST_FILESYSTEM_PASSTHROUGH
                "external-filesystem" -> CompartmentResidualAuthority.EXTERNAL_FILESYSTEM_SERVICE
                else -> return null
            }
        }.toSet()
        return when (fields[1]) {
            "active" -> RuntimeObservation(
                state,
                effectiveGuarantees = guarantees,
                residualAuthority = residualAuthority,
                providerDomainId = fields[4].toIntOrNull()?.takeIf { it > 0 },
            )
            "inactive" -> RuntimeObservation(state, plannedGuarantees = guarantees, plannedResidualAuthority = residualAuthority)
            "unconfirmed" -> RuntimeObservation(state)
            else -> null
        }
    }

    override fun failedOperation(request: EngineRequest.Lifecycle, code: Int): ContainerLifecycleReply =
        when {
            request is EngineRequest.Start -> activationFailure(code)
            request is EngineRequest.Stop && code == SHUTDOWN_UNCONFIRMED_EXIT -> shutdownUnconfirmed()
            request is EngineRequest.Stop && code == SHUTDOWN_CRASHED_EXIT -> shutdownCrashed()
            request is EngineRequest.Stop && (code == NOT_STOPPABLE_EXIT || code == EXECUTION_CHANGED_EXIT) -> ContainerLifecycleReply.Unavailable(
                "The enrolled VM is no longer active or its execution changed. Refresh its status.",
            )
            else -> super.failedOperation(request, code)
        }

    private fun activationFailure(code: Int): ContainerLifecycleReply = when (code) {
        KERNEL_REQUIREMENT_EXIT -> ContainerLifecycleReply.Unavailable(
            "Unmet guarantee: SEPARATE_KERNEL. The enrolled domain lacks verified full-system QEMU or KVM configuration.",
        )
        HOST_FILESYSTEM_EXIT -> ContainerLifecycleReply.Unavailable(
            "Unmet guarantee: MEDIATED_FILES. The enrolled VM directly maps a host directory outside Mytop file mediation.",
        )
        FILE_MEDIATION_UNVERIFIED_EXIT -> ContainerLifecycleReply.Unavailable(
            "Unmet guarantee: MEDIATED_FILES. Mytop has no verified file mediation for the enrolled VM.",
        )
        EXTERNAL_FILESYSTEM_EXIT -> ContainerLifecycleReply.Unavailable(
            "Unmet guarantee: MEDIATED_FILES. The enrolled VM uses an external filesystem service outside verified Mytop file mediation.",
        )
        NOT_RESUMABLE_EXIT -> ContainerLifecycleReply.Unavailable(
            "The enrolled VM is no longer paused or suspended. Refresh its status.",
        )
        else -> ContainerLifecycleReply.Failed(
            failureWithReason(
                "Libvirt could not start the VM", lastProviderText,
                "Libvirt could not activate the enrolled VM. Check the service log and refresh its state.",
            ),
            code,
        )
    }

    override fun failureReason(request: EngineRequest.Lifecycle): String = failureWithReason(
        "Libvirt could not ${request.operation} the VM", lastProviderText,
        "The libvirt QEMU operation failed. ${libvirtConnectionHint(connection)} Check that the domain UUID exists",
    )

    internal companion object {
        const val KERNEL_REQUIREMENT_EXIT = 77
        const val HOST_FILESYSTEM_EXIT = 78
        const val FILE_MEDIATION_UNVERIFIED_EXIT = 79
        const val EXTERNAL_FILESYSTEM_EXIT = 80
        const val NOT_RESUMABLE_EXIT = 81
        const val NOT_PAUSABLE_EXIT = 82
        const val NOT_STOPPABLE_EXIT = 83
        const val LIBVIRT_ERROR_EXIT = 85
        const val SHUTDOWN_CRASHED_EXIT = 86
        const val SHUTDOWN_UNCONFIRMED_EXIT = 87

        val LIFECYCLE = libvirtDomainStates + """
            import sys
            import time
            import xml.etree.ElementTree as xml

            def domain_configuration(connection, domain, *, inactive):
                try:
                    flags = libvirt.VIR_DOMAIN_XML_INACTIVE if inactive else 0
                    if inactive and domain.hasManagedSaveImage(0):
                        description = domain.managedSaveGetXMLDesc(0)
                    else:
                        description = domain.XMLDesc(flags)
                    root = xml.fromstring(description)
                    if connection.getType() == "QEMU" and root.tag == "domain" and root.findtext("uuid") == domain.UUIDString():
                        return root
                except (libvirt.libvirtError, xml.ParseError):
                    pass
                return None

            def full_system_guest(root):
                return root is not None and root.get("type") in ("qemu", "kvm") and root.findtext("os/type") == "hvm"

            def filesystem_exposures(root):
                exposures = set()
                if root is None:
                    return exposures
                for filesystem in root.findall("./devices/filesystem"):
                    if filesystem.get("type", "mount") != "mount":
                        continue
                    source = filesystem.find("source")
                    if source is None:
                        continue
                    if source.get("dir"):
                        exposures.add("host-filesystem")
                    if source.get("socket"):
                        exposures.add("external-filesystem")
                return exposures

            def same_active_domain(connection, domain_uuid, domain, unavailable):
                previous_id = domain.ID()
                if expected_domain_id != "-":
                    unavailable = $EXECUTION_CHANGED_EXIT
                    if previous_id != int(expected_domain_id):
                        sys.exit(unavailable)
                if previous_id <= 0:
                    sys.exit(unavailable)
                try:
                    current = connection.lookupByUUIDString(domain_uuid)
                except libvirt.libvirtError as error:
                    if error.get_error_code() == libvirt.VIR_ERR_NO_DOMAIN:
                        sys.exit(unavailable)
                    raise
                if current.UUIDString() != domain_uuid or not current.isActive() or current.ID() != previous_id:
                    sys.exit(unavailable)
                return current

            operation, domain_uuid, require_kernel, require_files, expected_domain_id = sys.argv[1:]
            connection = libvirt.openReadOnly("qemu:///session") if operation == "inspect" else libvirt.open("qemu:///session")
            try:
                if connection.getType() != "QEMU" or connection.getURI() != "qemu:///session":
                    raise RuntimeError("The connection is not the expected QEMU user session")
                domain = connection.lookupByUUIDString(domain_uuid)
                if domain.UUIDString() != domain_uuid:
                    raise RuntimeError("The provider did not confirm the enrolled VM UUID")
                if operation in ("start", "resume"):
                    if require_kernel == "true" or require_files == "true":
                        if operation == "resume" and expected_domain_id != "-":
                            domain = same_active_domain(connection, domain_uuid, domain, $NOT_RESUMABLE_EXIT)
                        root = domain_configuration(connection, domain, inactive=operation == "start")
                        if operation == "resume" and expected_domain_id != "-":
                            domain = same_active_domain(connection, domain_uuid, domain, $NOT_RESUMABLE_EXIT)
                        if require_files == "true":
                            exposures = filesystem_exposures(root)
                            if "host-filesystem" in exposures:
                                sys.exit($HOST_FILESYSTEM_EXIT)
                            if "external-filesystem" in exposures:
                                sys.exit($EXTERNAL_FILESYSTEM_EXIT)
                            sys.exit($FILE_MEDIATION_UNVERIFIED_EXIT)
                        if not full_system_guest(root):
                            sys.exit($KERNEL_REQUIREMENT_EXIT)
                    if operation == "start":
                        domain.create()
                    else:
                        current = same_active_domain(connection, domain_uuid, domain, $NOT_RESUMABLE_EXIT)
                        state = current.state()[0]
                        if state not in (libvirt.VIR_DOMAIN_PAUSED, libvirt.VIR_DOMAIN_PMSUSPENDED):
                            sys.exit($NOT_RESUMABLE_EXIT)
                        current = same_active_domain(connection, domain_uuid, current, $NOT_RESUMABLE_EXIT)
                        if state == libvirt.VIR_DOMAIN_PAUSED:
                            current.resume()
                        else:
                            current.pMWakeup(0)
                elif operation == "pause":
                    current = same_active_domain(connection, domain_uuid, domain, $NOT_PAUSABLE_EXIT)
                    if current.state()[0] != libvirt.VIR_DOMAIN_RUNNING:
                        sys.exit($NOT_PAUSABLE_EXIT)
                    current = same_active_domain(connection, domain_uuid, current, $NOT_PAUSABLE_EXIT)
                    current.suspend()
                elif operation in ("stop", "force-stop"):
                    current = same_active_domain(connection, domain_uuid, domain, $NOT_STOPPABLE_EXIT)
                    if operation == "force-stop":
                        current.destroy()
                    else:
                        active_id = current.ID()
                        current.shutdown()
                        deadline = time.monotonic() + 15
                        while True:
                            current = connection.lookupByUUIDString(domain_uuid)
                            if current.UUIDString() != domain_uuid:
                                sys.exit($EXECUTION_CHANGED_EXIT)
                            active = current.isActive()
                            if active and current.ID() != active_id:
                                sys.exit($EXECUTION_CHANGED_EXIT)
                            state = current.state()[0]
                            if state == libvirt.VIR_DOMAIN_CRASHED:
                                sys.exit($SHUTDOWN_CRASHED_EXIT)
                            if state == libvirt.VIR_DOMAIN_SHUTOFF and not active and not current.isActive():
                                break
                            if time.monotonic() >= deadline:
                                sys.exit($SHUTDOWN_UNCONFIRMED_EXIT)
                            time.sleep(0.25)
                elif operation == "inspect":
                    active = domain.isActive()
                    active_id = domain.ID() if active else None
                    state = DOMAIN_STATES.get(domain.state()[0], "unknown")
                    root = domain_configuration(connection, domain, inactive=not active)
                    mode = "unconfirmed"
                    current = connection.lookupByUUIDString(domain_uuid)
                    same_execution = (current.UUIDString() == domain_uuid
                        and active == current.isActive()
                        and (not active or active_id == current.ID()))
                    if not same_execution:
                        state = "unknown"
                    elif active:
                        # Execution identity and readable isolation metadata are independent.
                        mode = "active"
                    elif root is not None:
                        mode = "inactive"
                    kernel = "full-system" if full_system_guest(root) else "unconfirmed"
                    filesystem = ",".join(sorted(filesystem_exposures(root))) or "unconfirmed"
                    observed_id = active_id if mode == "active" else "-"
                    print(state, mode, kernel, filesystem, observed_id)
                else:
                    raise ValueError("Unsupported lifecycle operation")
            except libvirt.libvirtError as error:
                if (operation == "stop" or expected_domain_id != "-") and error.get_error_code() == libvirt.VIR_ERR_NO_DOMAIN:
                    sys.exit($EXECUTION_CHANGED_EXIT)
                if operation != "inspect":
                    # Libvirt's own message, for the person; the exit code says only that it failed.
                    print("libvirt-error: " + error.get_error_message().replace("\n", " ")[:200])
                    sys.exit($LIBVIRT_ERROR_EXIT)
                raise
            finally:
                connection.close()
        """.trimIndent()
    }
}

internal const val EXECUTION_CHANGED_EXIT = 84
internal const val EXECUTION_CHANGED = "The selected execution has changed or cannot be verified. Refresh the compartment state."
