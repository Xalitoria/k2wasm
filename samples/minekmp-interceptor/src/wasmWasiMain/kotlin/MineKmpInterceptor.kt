package sample.minekmp

import com.xalitoria.k2wasm.runtime.WasmCapability
import com.xalitoria.k2wasm.runtime.WasmFuelBudget
import com.xalitoria.k2wasm.runtime.WasmNoAlloc
import com.xalitoria.k2wasm.runtime.withScratchBuffer
import kotlin.wasm.WasmExport
import kotlin.wasm.WasmImport

@WasmCapability("packets")
@WasmImport("xali-server", "event_read_payload")
external fun eventReadPayload(outPtr: Int, outCap: Int): Int

@WasmCapability("world-read")
@WasmImport("xali-server", "world_get_block")
external fun worldGetBlock(x: Int, y: Int, z: Int): Int

@WasmCapability("pipeline")
@WasmImport("xali-server", "player_send_ping")
external fun playerSendPing(entityId: Int, transactionId: Int): Int

@WasmCapability("player-control")
@WasmImport("xali-server", "player_teleport")
external fun playerTeleport(
    entityId: Int,
    xBits: Long,
    yBits: Long,
    zBits: Long,
    yawBits: Int,
    pitchBits: Int,
): Int

@WasmCapability("log")
@WasmImport("xali-server", "log_i32")
external fun logI32(code: Int)

private const val PLAYER_MOVE_BYTES: Int = 52
private const val MOVE_FLAG_ON_GROUND: Int = 1 shl 0

@WasmNoAlloc
@WasmFuelBudget(1_000)
@WasmExport("on_enable")
fun onEnable(): Int = 1

/**
 * Reads the 52-byte little-endian `PLAYER_MOVE` payload into a safely allocated linear-memory
 * scratch buffer (never clobbering address `0`), checks the block beneath the player, and sends
 * a transaction ping fence when airborne above Y = 320.
 *
 * Returns `0` (PASS), `1` (MODIFY), or `2` (CANCEL).
 */
@WasmFuelBudget(250_000)
@WasmExport("on_player_move")
fun onPlayerMove(entityId: Int): Int = withScratchBuffer(capacityBytes = 256) { scratch ->
    val bytesRead = eventReadPayload(scratch.baseAddress, PLAYER_MOVE_BYTES)
    if (bytesRead < PLAYER_MOVE_BYTES) return@withScratchBuffer 0

    val x = scratch.getDoubleLe(8)
    val y = scratch.getDoubleLe(16)
    val z = scratch.getDoubleLe(24)
    val flags = scratch.getIntLe(40)
    val onGround = (flags and MOVE_FLAG_ON_GROUND) != 0

    val blockBelow = worldGetBlock(x.toInt(), y.toInt() - 1, z.toInt())
    if (!onGround && y > 320.0 && blockBelow == 0) {
        logI32(entityId)
        playerSendPing(entityId, 1001)
        playerTeleport(entityId, x.toRawBits(), 320.0.toRawBits(), z.toRawBits(), 0, 0)
        return@withScratchBuffer 2 // CANCEL
    }
    0 // PASS
}
