package sample.hello

import com.xalitoria.k2wasm.runtime.WasmCapability
import com.xalitoria.k2wasm.runtime.WasmFuelBudget
import com.xalitoria.k2wasm.runtime.WasmNoAlloc
import kotlin.wasm.WasmExport
import kotlin.wasm.WasmImport

@WasmCapability("host-info")
@WasmImport("env", "host_version")
external fun hostVersion(): Int

@WasmCapability("log")
@WasmImport("env", "log_i32")
external fun logI32(code: Int)

@WasmNoAlloc("Simple startup hook")
@WasmFuelBudget(1_000)
@WasmExport("on_enable")
fun onEnable(): Int {
    val version = hostVersion()
    logI32(version)
    return version
}

@WasmExport("add_values")
fun addValues(left: Int, right: Int): Int {
    require(left >= -1_000_000 && right >= -1_000_000) {
        "Inputs $left and $right are out of range for addValues"
    }
    return left + right
}
