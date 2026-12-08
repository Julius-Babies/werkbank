package app.werkbank.shared.domains

/**
 * Label that marks the remote variant of a cloud domain: `<destination>.<user>.remote.<suffix>`.
 *
 * A device may point the regular cloud domain of its own projects to localhost. The remote variant
 * never is, so it always reaches the cloud proxy, which treats it exactly like the regular domain.
 */
const val REMOTE_LABEL = "remote"
