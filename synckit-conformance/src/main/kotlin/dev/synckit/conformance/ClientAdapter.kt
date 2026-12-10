package dev.synckit.conformance

import kotlinx.serialization.json.JsonObject

/**
 * What a client under test exposes to the scenario runner. [ReferenceClient] is the JVM implementation;
 * a client in another technology implements the same operations in its own test harness and replays the
 * JSON scenarios.
 */
interface ClientAdapter {
    fun register(username: String, password: String, deviceName: String, inviteCode: String?)
    fun login(username: String, password: String, deviceName: String)

    /** Local write (sets the given fields). Creates the record when new; [spaceId] null keeps its space (or personal). */
    fun edit(type: String, id: String, fields: JsonObject, spaceId: String?)
    fun delete(type: String, id: String)

    /** Saves a file locally and links it to the record under [name]. */
    fun attach(type: String, id: String, name: String, bytes: ByteArray, mimeType: String)

    /** One full sync: upload blobs, push, refresh spaces, pull until done. */
    fun sync()

    /** Live local records. */
    fun records(): Map<Pair<String, String>, JsonObject>

    /** Downloads (or reads from the local cache) the file attached to a record under [name]. */
    fun attachment(type: String, id: String, name: String): ByteArray?

    // Session details the runner needs for space management calls (not part of the sync contract).
    val accessToken: String
    val personalSpaceId: String
}
