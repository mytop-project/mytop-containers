package dev.droidtop.shared.containers.agent

import dev.droidtop.shared.containers.engine.EngineRequest

/** Uses the distro's libvirt binding and resolves domains exclusively by UUID. */
internal class LibvirtQemuSession(allowedId: String) : ProcessLifecycleBackend(allowedId, "libvirt QEMU") {
    override fun command(request: EngineRequest.Lifecycle): ProcessBuilder =
        ProcessBuilder("/usr/bin/python3", "-I", "-c", LIFECYCLE, request.operation, allowedId)

    override fun inspectState(output: String): String? = output.takeIf(containerStateName::matches)

    override fun failureReason(request: EngineRequest.Lifecycle): String =
        "The libvirt QEMU session operation failed. Check that python3-libvirt is installed, the service user can open qemu:///session, and the domain UUID exists"

    private companion object {
        val LIFECYCLE = """
            import sys
            import libvirt

            operation, domain_uuid = sys.argv[1:]
            connection = libvirt.openReadOnly("qemu:///session") if operation == "inspect" else libvirt.open("qemu:///session")
            try:
                domain = connection.lookupByUUIDString(domain_uuid)
                if operation == "start":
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
                    print(states.get(domain.state()[0], "unknown"))
                else:
                    raise ValueError("Unsupported lifecycle operation")
            finally:
                connection.close()
        """.trimIndent()
    }
}
