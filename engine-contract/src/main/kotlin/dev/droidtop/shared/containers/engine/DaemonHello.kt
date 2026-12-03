package dev.droidtop.shared.containers.engine

import kotlinx.serialization.Serializable

/**
 * The reply to `daemon-capabilities`. A client that gets it may declare [protocol] on later requests to see the
 * compartment kinds in [compartmentKinds]; a client that does not declare sees only the original two kinds.
 */
@Serializable
data class DaemonHello(val protocol: Int, val compartmentKinds: List<CompartmentBackend>)
