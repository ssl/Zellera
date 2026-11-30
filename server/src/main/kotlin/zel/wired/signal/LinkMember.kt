package zel.wired.signal

data class LinkMember(
    val linkId: Int,
    val roomId: Int,
    val hearsOwnRoom: Boolean,
    val rowId: Int = linkId,
)
