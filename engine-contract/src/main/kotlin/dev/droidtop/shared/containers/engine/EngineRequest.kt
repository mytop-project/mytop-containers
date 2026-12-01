package dev.droidtop.shared.containers.engine

/**
 * Typed operations shared by the command and API front ends of the container engine.
 * The caller-facing adapter validates its syntax and the host authorizes and executes the request.
 */
sealed interface EngineRequest {
    /** Operations on existing containers that report a typed lifecycle result. */
    sealed interface Lifecycle : EngineRequest {
        val operation: String
        val containers: List<String>
    }
    /** `ps`: [all] includes stopped containers, and [quiet] requests names only. [format] is the caller's display format. */
    data class Ps(val all: Boolean, val quiet: Boolean, val format: String? = null) : EngineRequest

    /** `images`: the images droidtop's store holds. */
    data class Images(val quiet: Boolean) : EngineRequest

    /** `rmi`: takes each of [images] out of the store (`ImageRemoval`); one a container came from only with [force]. */
    data class RemoveImages(val images: List<String>, val force: Boolean) : EngineRequest

    /**
     * `logs`: the last [tail] lines of a container's program log; with [follow] (`-f`), then what it writes next, until
     * its program ends (mytop-project/tracker#715). [sinceMs] and [untilMs] bound the lines by when they were written
     * (`LogTimes`); null is no bound.
     */
    data class Logs(
        val container: String,
        val tail: Int,
        val follow: Boolean = false,
        val sinceMs: Long? = null,
        val untilMs: Long? = null,
    ) : EngineRequest

    /** `start`: starts each container's own program. */
    data class Start(override val containers: List<String>) : Lifecycle {
        override val operation: String get() = "start"
    }

    /** `stop`: stops each container's own program. */
    data class Stop(override val containers: List<String>) : Lifecycle {
        override val operation: String get() = "stop"
    }

    /** `pull`: puts [image] in droidtop's one image store. */
    data class Pull(val image: String) : EngineRequest

    /**
     * Create a new container from [image] with an optional [name]. [start] and [detach] control how it runs.
     */
    data class Run(
        val image: String,
        val name: String?,
        /** Replaces the image's `Cmd` when given (never its entrypoint). */
        val args: List<String>? = null,
        /** `NAME=VALUE` entries added after the image's own environment. */
        val env: List<String> = emptyList(),
        /** Folders the person already mapped (docs/SPEC.md 3d "Home and folders"), by name; never a host path. */
        val volumes: List<String> = emptyList(),
        /** `--restart`; the tools' own default, `no`, when not given (docs/SPEC.md 3d, "Restart policies"). */
        val restart: RestartPolicy = RestartPolicy.No,
        /** Podman's `--pod`: the pod the container joins, or a new one to make when [newPod] (`--pod new:NAME`). */
        val pod: String? = null,
        val newPod: Boolean = false,
        /** `-p PORT:PORT`: ports published on the same number, which they are anyway (docs/SPEC.md 3d, D13). */
        val publish: List<ExposedPort> = emptyList(),
        /** False for `create`: the container is made and its program is not started. */
        val start: Boolean = true,
        /** `--label KEY=VALUE`, the Engine API's `Labels`: kept with the container and reported back. */
        val labels: Map<String, String> = emptyMap(),
        /** Networks of droidtop's own the container joins (the Engine API's NetworkMode and EndpointsConfig). */
        val networks: List<NetworkJoin> = emptyList(),
        /** `--rm`, the Engine API's AutoRemove: the container is removed once its program has run and ended. */
        val autoRemove: Boolean = false,
        /**
         * `--entrypoint`, the APIs' Entrypoint: replaces the image's entrypoint, and with it the image's `Cmd` when no
         * [args] are given, as Docker does. An empty list clears it (`--entrypoint ""`). Null keeps the image's.
         */
        val entrypoint: List<String>? = null,
        /** `-w`, the APIs' WorkingDir: the absolute folder the program starts in. Null keeps the image's. */
        val workdir: String? = null,
        /** `-u`, the APIs' User (`ContainerUser`): who the program runs as. Null keeps the image's own `User`. */
        val user: String? = null,
        /**
         * False for a `run` without `-d`: the command front stays attached, printing the program's output as it comes
         * and ending with its exit code, as Docker's and Podman's do. True for `-d` and for the APIs, whose clients
         * attach on their own.
         */
        val detach: Boolean = true,
    ) : EngineRequest

    /** A network a new container joins, by its id, and the aliases it was given there. */
    data class NetworkJoin(val networkId: String, val aliases: List<String> = emptyList())

    /** `restart`: stops each container's own program, then starts it. */
    data class Restart(val containers: List<String>) : EngineRequest

    /** `inspect`: each container's details as JSON, in the tool's own shape. */
    data class Inspect(override val containers: List<String>) : Lifecycle {
        override val operation: String get() = "inspect"
    }

    /** `rm`: deletes each container; [force] stops a running program first, as Docker's `-f` does. */
    data class Remove(val containers: List<String>, val force: Boolean) : EngineRequest

    /** `exec`: runs [command] inside [container] with [env], [workdir] and [user]. */
    data class Exec(
        val container: String,
        val command: List<String>,
        val env: Map<String, String>,
        val workdir: String?,
        val user: String? = null,
    ) : EngineRequest

    /** Not run: [text] goes to stdout when [code] is 0 (help), to stderr otherwise. */
    data class Answer(val text: String, val code: Int) : EngineRequest

    /** `info`: what droidtop's engine is and which kernel features this device gives it (D10). */
    data object Info : EngineRequest

    /** Podman's `pod create`: a new pod named [name] (a name of droidtop's when null). Pods: docs/SPEC.md 3d, D12. */
    data class PodCreate(val name: String?) : EngineRequest

    /** Podman's `pod ps`: every pod; [quiet] prints only ids. */
    data class PodList(val quiet: Boolean) : EngineRequest

    /** Podman's `pod rm`: removes each pod and its stopped containers; [force] stops and removes running ones too. */
    data class PodRemove(val pods: List<String>, val force: Boolean) : EngineRequest

    /** Podman's `pod start`: starts the program of every container in each pod. */
    data class PodStart(val pods: List<String>) : EngineRequest

    /** Podman's `pod stop`: stops the program of every container in each pod. */
    data class PodStop(val pods: List<String>) : EngineRequest

    /** `network create`: a new network named [name] (docs/SPEC.md 3d, "Networks"). */
    data class NetworkCreate(val name: String) : EngineRequest

    /** `network ls`: every network, droidtop's own three first; [quiet] prints only ids. */
    data class NetworkList(val quiet: Boolean) : EngineRequest

    /** `network rm`: removes each network no running container is on. */
    data class NetworkRemove(val networks: List<String>) : EngineRequest
}
