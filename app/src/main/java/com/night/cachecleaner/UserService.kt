package com.night.cachecleaner

import kotlin.system.exitProcess

/** Runs inside Shizuku's process with shell (adb) privileges. */
class UserService : IUserService.Stub() {
    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String): String {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        p.waitFor()
        return out + err
    }
}
