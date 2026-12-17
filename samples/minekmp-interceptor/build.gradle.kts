import java.nio.ByteBuffer
import java.nio.ByteOrder

plugins {
    id("com.xalitoria.k2wasm")
}

version = "0.1.0"

fun playerMovePayload(x: Double, y: Double, z: Double, onGround: Boolean): ByteArray =
    ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).apply {
        putDouble(8, x)
        putDouble(16, y)
        putDouble(24, z)
        putInt(40, if (onGround) 1 else 0)
    }.array()

k2wasm {
    moduleName = "minekmp-interceptor"
    outputFileName = "plugin.wasm"
    profile("tiny")
    runtimeTarget("chasm")
    strictReactor()

    ir {
        noAllocMode = "error"
        forbidApi("kotlin.text.Regex")
    }

    contract {
        allowSafeWasiPreview1()
        allowImports(
            "xali-server",
            mapOf(
                "event_read_payload" to "(i32, i32) -> i32",
                "event_write_override" to "(i32, i32) -> i32",
                "world_get_block" to "(i32, i32, i32) -> i32",
                "player_send_ping" to "(i32, i32) -> i32",
                "player_teleport" to "(i32, i64, i64, i64, i32, i32) -> i32",
                "log_i32" to "(i32) -> ()",
            ),
        )
        requireDocumentedCapabilities = true
        requireMemoryExport = true
        requireExport("on_enable", signature = "() -> i32")
        requireExport("on_player_move", signature = "(i32) -> i32")
    }

    verify {
        mockI32("xali-server.world_get_block", 0)
        mockI32("xali-server.player_send_ping", 0)
        // Call 1: grounded at y = 64 -> PASS (0), no corrective outbound calls.
        mockBytes("xali-server.event_read_payload", playerMovePayload(0.0, 64.0, 0.0, onGround = true))
        // Call 2: airborne at y = 350 over air -> CANCEL (2), logs + pings + teleports back to y = 320.
        mockBytes("xali-server.event_read_payload", playerMovePayload(0.0, 350.0, 0.0, onGround = false))
        smokeCall("on_enable", expectedI32 = 1)
        smokeCall("on_player_move", args = listOf(42), expectedI32 = 0) {
            expectNoCall("xali-server.log_i32")
            expectNoCall("xali-server.player_send_ping")
            expectNoCall("xali-server.player_teleport")
        }
        smokeCall("on_player_move", args = listOf(42), expectedI32 = 2) {
            expectCall("xali-server.log_i32", args = listOf(i32(42)), count = 1)
            expectCall("xali-server.player_send_ping", args = listOf(i32(42), i32(1001)), count = 1)
            expectCall(
                "xali-server.player_teleport",
                args = listOf(
                    i32(42),
                    i64(0.0.toRawBits()),
                    i64(320.0.toRawBits()),
                    i64(0.0.toRawBits()),
                    i32(0),
                    i32(0),
                ),
                count = 1,
            )
        }
    }

    bundle {
        enabled = true
        includeAbiDescriptor = true
        outputFile = layout.buildDirectory.file("dist/minekmp-interceptor-$version.mkmp")
        entryName = "plugin.wasm"
        include("manifest.toml")
        forbidPathPrefix("assets/minecraft/")
    }
}
