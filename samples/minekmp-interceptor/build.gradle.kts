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
        noAllocMode = "warn"
        forbidApi("kotlin.text.Regex")
    }

    contract {
        allowSafeWasiPreview1()
        allowImports(
            "xali-server",
            "event_read_payload",
            "event_write_override",
            "world_get_block",
            "player_send_ping",
            "player_teleport",
            "log_i32",
        )
        requireDocumentedCapabilities = true
        requireMemoryExport = true
        requireExport("on_enable", signature = "() -> i32")
        requireExport("on_player_move", signature = "(i32) -> i32")
    }

    verify {
        mockI32("xali-server.world_get_block", 0)
        mockI32("xali-server.player_send_ping", 0)
        // Call 1: grounded at y = 64 -> PASS (0).
        mockBytes("xali-server.event_read_payload", playerMovePayload(0.0, 64.0, 0.0, onGround = true))
        // Call 2: airborne at y = 350 over air -> CANCEL (2).
        mockBytes("xali-server.event_read_payload", playerMovePayload(0.0, 350.0, 0.0, onGround = false))
        smokeCall("on_enable", expectedI32 = 1)
        smokeCall("on_player_move", args = listOf(42), expectedI32 = 0)
        smokeCall("on_player_move", args = listOf(42), expectedI32 = 2)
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
