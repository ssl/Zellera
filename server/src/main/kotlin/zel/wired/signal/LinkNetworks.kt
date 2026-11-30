package zel.wired.signal

fun interface LinkNetworks {
    fun members(rowId: Int): List<LinkMember>

    companion object {
        val None: LinkNetworks = LinkNetworks { emptyList() }
    }
}
