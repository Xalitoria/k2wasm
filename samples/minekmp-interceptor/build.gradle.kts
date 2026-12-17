import com.xalitoria.k2wasm.core.OptimizationProfile
import com.xalitoria.k2wasm.core.WasmRuntimeTarget

plugins {
    id("com.xalitoria.k2wasm")
}

version = "0.1.0"

k2wasm {
    moduleName = "minekmp-interceptor"
    outputFileName = "plugin.wasm"
    profile = OptimizationProfile.TINY
    runtimeTarget = WasmRuntimeTarget.CHASM
    addRuntimeDependency = true
    convertStartToInitialize = true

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
        requireMemoryExport = true
        requireExport("on_enable", signature = "() -> i32")
        requireExport("on_player_move", signature = "(i32) -> i32")
        forbidStartSection = true
        forbidCustomSections = true
    }

    verify {
        mockI32("xali-server.event_read_payload", 52)
        mockI32("xali-server.world_get_block", 1)
        mockI32("xali-server.player_send_ping", 0)
        smokeCall("on_enable", expectedI32 = 1)
        smokeCall("on_player_move", args = listOf(42), expectedI32 = 0)
    }

    bundle {
        enabled = true
        outputFile = layout.buildDirectory.file("dist/minekmp-interceptor-$version.mkmp")
        entryName = "plugin.wasm"
        include(file("manifest.toml"))
        forbidPathPrefix("assets/minecraft/")
    }
}
