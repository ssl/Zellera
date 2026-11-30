package zel.wired.link

data class LinkPlace(
    val playerId: Int,
    val roomId: Int,
    val furniId: Int,
    val isLink: Boolean,
    val owned: Boolean,
    val roomLinks: Map<Int, Int>,
    val rowId: Int = furniId,
) {
    fun linkedHere(network: LinkNetwork): Boolean = network.members.any { it in roomLinks }

    fun others(network: LinkNetwork): List<Int> = network.members.filter { it != rowId }.mapNotNull { roomLinks[it] }
}
