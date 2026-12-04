package aasmaan.player.download

/** The download whose arriving segments the player is reading, if any. */
object LiveReaders {
    @Volatile var held: String? = null

    fun holds(id: String) = held == id
}
