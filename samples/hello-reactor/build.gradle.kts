plugins {
    id("com.xalitoria.k2wasm")
}

version = "0.1.0"

k2wasm {
    moduleName = "hello-reactor"
    profile("tiny")
    runtimeTarget("chasm")
    strictReactor()
    dropExports.add("memory")

    ir {
        noAllocMode = "error"
        forbidApi("kotlin.text.Regex")
    }

    contract {
        allowImports("env", "host_version", "log_i32")
        requireDocumentedCapabilities = true
        requireExport("on_enable", signature = "() -> i32")
        requireExport("add_values", signature = "(i32, i32) -> i32")
    }

    verify {
        mockI32("env.host_version", 778)
        smokeCall("on_enable", expectedI32 = 778)
        smokeCall("add_values", args = listOf(19, 23), expectedI32 = 42)
        smokeCall("add_values", args = listOf(-2_000_000, 1), expectTrap = true)
    }
}
