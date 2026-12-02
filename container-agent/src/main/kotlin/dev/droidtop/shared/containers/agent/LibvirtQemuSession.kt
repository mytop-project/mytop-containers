package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.CompartmentGuarantee
import dev.droidtop.shared.containers.engine.ContainerLifecycleReply
import dev.droidtop.shared.containers.engine.EngineRequest

/** Uses the distro's libvirt binding and resolves domains exclusively by UUID. */
internal class LibvirtQemuSession(allowedId: String) : ProcessLifecycleBackend(allowedId, "libvirt QEMU") {
    override fun command(request: EngineRequest.Lifecycle): ProcessBuilder = providerCommand(request, "optional")

    fun startWithSeparateKernel(request: EngineRequest.Start): ContainerLifecycleReply =
        executeOperation(request, providerCommand(request, "required"))

    private fun providerCommand(request: EngineRequest.Lifecycle, kernelRequirement: String): ProcessBuilder =
        ProcessBuilder("/usr/bin/python3", "-I", "-c", LIFECYCLE, request.operation, allowedId, kernelRequirement)

    override fun decodeObservation(output: String): RuntimeObservation? {
        val state = output.substringBefore(' ').takeIf(containerStateName::matches) ?: return null
        val separateKernel = setOf(CompartmentGuarantee.SEPARATE_KERNEL)
        return when (output.substringAfter(' ', "")) {
            "active-full-system" -> RuntimeObservation(state, effectiveGuarantees = separateKernel)
            "configured-full-system" -> RuntimeObservation(state, plannedGuarantees = separateKernel)
            "unconfirmed" -> RuntimeObservation(state)
            else -> null
        }
    }

    override fun failedOperation(request: EngineRequest.Lifecycle, code: Int): ContainerLifecycleReply =
        if (request is EngineRequest.Start && code == KERNEL_REQUIREMENT_EXIT) {
            ContainerLifecycleReply.Unavailable("Unmet guarantee: SEPARATE_KERNEL. The enrolled domain lacks verified full-system QEMU or KVM configuration.")
        } else {
            super.failedOperation(request, code)
        }

    override fun failureReason(request: EngineRequest.Lifecycle): String =
        "The libvirt QEMU session operation failed. Check that python3-libvirt is installed, the service user can open qemu:///session, and the domain UUID exists"

    private companion object {
        const val KERNEL_REQUIREMENT_EXIT = 77

        val LIFECYCLE = """
            import sys
            import xml.etree.ElementTree as xml
            import libvirt

            def full_system_guest(connection, domain, *, inactive):
                try:
                    flags = libvirt.VIR_DOMAIN_XML_INACTIVE if inactive else 0
                    if inactive and domain.hasManagedSaveImage(0):
                        description = domain.managedSaveGetXMLDesc(0)
                    else:
                        description = domain.XMLDesc(flags)
                    root = xml.fromstring(description)
                    return (
                        connection.getType() == "QEMU"
                        and root.tag == "domain"
                        and root.get("type") in ("qemu", "kvm")
                        and root.findtext("uuid") == domain.UUIDString()
                        and root.findtext("os/type") == "hvm"
                    )
                except (libvirt.libvirtError, xml.ParseError):
                    return False

            operation, domain_uuid, kernel_requirement = sys.argv[1:]
            connection = libvirt.openReadOnly("qemu:///session") if operation == "inspect" else libvirt.open("qemu:///session")
            try:
                domain = connection.lookupByUUIDString(domain_uuid)
                if operation == "start":
                    if kernel_requirement == "required" and not full_system_guest(connection, domain, inactive=True):
                        sys.exit($KERNEL_REQUIREMENT_EXIT)
                    domain.create()
                elif operation == "stop":
                    domain.shutdown()
                elif operation == "inspect":
                    states = {
                        libvirt.VIR_DOMAIN_NOSTATE: "unknown",
                        libvirt.VIR_DOMAIN_RUNNING: "running",
                        libvirt.VIR_DOMAIN_BLOCKED: "blocked",
                        libvirt.VIR_DOMAIN_PAUSED: "paused",
                        libvirt.VIR_DOMAIN_SHUTDOWN: "shutting-down",
                        libvirt.VIR_DOMAIN_SHUTOFF: "shutoff",
                        libvirt.VIR_DOMAIN_CRASHED: "crashed",
                        libvirt.VIR_DOMAIN_PMSUSPENDED: "suspended",
                    }
                    active = domain.isActive()
                    active_id = domain.ID() if active else None
                    state = states.get(domain.state()[0], "unknown")
                    mode = "unconfirmed"
                    if full_system_guest(connection, domain, inactive=not active):
                        if active == domain.isActive() and (not active or active_id == domain.ID()):
                            mode = "active-full-system" if active else "configured-full-system"
                    print(state, mode)
                else:
                    raise ValueError("Unsupported lifecycle operation")
            finally:
                connection.close()
        """.trimIndent()
    }
}
