/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.engine

object VmProbeParser {

    fun parseKeyValues(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            val eq = line.indexOf('=')
            if (eq > 0) {
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                if (key.isNotEmpty()) out[key] = value
            }
        }
        return out
    }

    fun parseHostCapabilities(stdout: String, error: String? = null): VmHostCapabilities {
        val kv = parseKeyValues(stdout)
        if (kv.isEmpty() && error != null) {
            return VmHostCapabilities(probeError = error)
        }
        return VmHostCapabilities(
            hostUid = kv["uid"]?.toIntOrNull() ?: -1,
            arch = kv["arch"].orEmpty().ifBlank { "unknown" },
            kernel = kv["kernel"].orEmpty().ifBlank { "unknown" },
            cpuCores = kv["cpu_cores"]?.toIntOrNull() ?: 0,
            totalRamMb = kv["total_ram_mb"]?.toLongOrNull() ?: 0L,
            availRamMb = kv["avail_ram_mb"]?.toLongOrNull() ?: 0L,
            ptraceOk = kv["ptrace_ok"] == "1",
            ptraceErrno = kv["ptrace_errno"]?.toIntOrNull() ?: 0,
            execMemOk = kv["exec_mem_ok"] == "1",
            execMemErrno = kv["exec_mem_errno"]?.toIntOrNull() ?: 0,
            rwxAnonOk = kv["rwx_anon_ok"] == "1",
            loaderPresent = kv["loader_present"] == "1",
            vbinderdPresent = kv["vbinderd_present"] == "1",
            guestFbPresent = kv["guest_fb_present"] == "1",
            servicemgrPresent = kv["servicemgr_present"] == "1",
            systemServerPresent = kv["system_server_present"] == "1",
            bionicToyboxPresent = kv["bionic_toybox_present"] == "1",
            dalvikvm64Present = kv["dalvikvm64_present"] == "1",
            unsharePrivOk = kv["unshare_priv_ok"] == "1",
            unshareUsernsOk = kv["unshare_userns_ok"] == "1",
            loopControlOk = kv["loop_control_ok"] == "1",
            kvmExists = kv["kvm_exists"] == "1",
            kvmRw = kv["kvm_rw"] == "1",
            overlayfsOk = kv["overlayfs_ok"] == "1",
            erofsOk = kv["erofs_ok"] == "1",
            binderfsOk = kv["binderfs_ok"] == "1",
            cgroupV2 = kv["cgroup_v2"] == "1",
            probeError = error,
        )
    }

    data class ParsedStatus(
        val running: Boolean,
        val pid: Int,
        val vbinderRunning: Boolean,
        val vbinderPid: Int,
        val servicemgrRunning: Boolean,
        val servicemgrPid: Int,
        val systemServerRunning: Boolean,
        val systemServerPid: Int,
        val rssKb: Long,
        val threads: Int,
    )

    fun parseStatus(stdout: String): ParsedStatus {
        val kv = parseKeyValues(stdout)
        return ParsedStatus(
            running = kv["running"] == "1",
            pid = kv["pid"]?.toIntOrNull() ?: -1,
            vbinderRunning = kv["vbinder_running"] == "1",
            vbinderPid = kv["vbinder_pid"]?.toIntOrNull() ?: -1,
            servicemgrRunning = kv["servicemgr_running"] == "1",
            servicemgrPid = kv["servicemgr_pid"]?.toIntOrNull() ?: -1,
            systemServerRunning = kv["system_server_running"] == "1",
            systemServerPid = kv["system_server_pid"]?.toIntOrNull() ?: -1,
            rssKb = kv["rss_kb"]?.toLongOrNull() ?: 0L,
            threads = kv["threads"]?.toIntOrNull() ?: 0,
        )
    }

    data class ParsedBootResult(
        val booted: Boolean,
        val pid: Int,
        val vbinderPid: Int,
        val servicemgrPid: Int,
        val systemServerPid: Int,
        val compositorActive: Boolean,
        val rssKb: Long,
        val guestRoot: Boolean,
        val guestOs: String,
    )

    fun parseBootResult(stdout: String): ParsedBootResult {
        val kv = parseKeyValues(stdout)
        return ParsedBootResult(
            booted = kv["booted"] == "1",
            pid = kv["pid"]?.toIntOrNull() ?: -1,
            vbinderPid = kv["vbinder_pid"]?.toIntOrNull() ?: -1,
            servicemgrPid = kv["servicemgr_pid"]?.toIntOrNull() ?: -1,
            systemServerPid = kv["system_server_pid"]?.toIntOrNull() ?: -1,
            compositorActive = kv["compositor"] == "1",
            rssKb = kv["rss_kb"]?.toLongOrNull() ?: 0L,
            guestRoot = kv["guest_root"] == "1",
            guestOs = kv["guest_os"].orEmpty().ifBlank { "Linux Rootless" },
        )
    }

    fun parseVbinderStats(
        statsOut: String,
        listOut: String = "",
        handle0Out: String = "",
    ): VbinderStatus {
        val kv = parseKeyValues(statsOut)
        if (kv["vbinder_ok"] != "1") {
            return VbinderStatus(online = false, error = statsOut.trim().ifBlank { "Offline" })
        }
        val services = listOut.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val handle0Services = handle0Out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("paradox_servicemgr:") }
            .toList()
        return VbinderStatus(
            online = true,
            brokerPid = kv["broker_pid"]?.toIntOrNull() ?: -1,
            contextMgrPid = kv["context_mgr_pid"]?.toIntOrNull() ?: 0,
            serviceCount = kv["services"]?.toIntOrNull() ?: services.size,
            clientCount = kv["clients"]?.toIntOrNull() ?: 0,
            transactionCount = kv["transactions"]?.toLongOrNull() ?: 0L,
            uptimeSec = kv["uptime_sec"]?.toLongOrNull() ?: 0L,
            services = services,
            handle0Services = handle0Services,
        )
    }

    data class ParsedGuestFbOnce(
        val ok: Boolean,
        val uid: Int,
        val statUid: Int,
        val vbinderHandle: Int,
        val binderVersion: Int,
        val frame: Int,
    )

    fun parseGuestFbOnce(stdout: String): ParsedGuestFbOnce {
        val line = stdout.lineSequence().firstOrNull { it.contains("GUEST_FB_OK") }
            ?: return ParsedGuestFbOnce(false, -1, -1, 0, 0, 0)
        val tokens = line.trim().split(Regex("\\s+"))
        val map = HashMap<String, String>()
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        return ParsedGuestFbOnce(
            ok = true,
            uid = map["uid"]?.toIntOrNull() ?: -1,
            statUid = map["st_uid"]?.toIntOrNull() ?: -1,
            vbinderHandle = map["vbinder_handle"]?.toIntOrNull() ?: 0,
            binderVersion = map["binder_v"]?.toIntOrNull() ?: 0,
            frame = map["frame"]?.toIntOrNull() ?: 0,
        )
    }

    data class ParsedBinderSelftest(
        val ok: Boolean,
        val version: Int,
        val ping: String,
        val check: String,
    )

    fun parseBinderSelftest(stdout: String): ParsedBinderSelftest {
        val line = stdout.lineSequence().firstOrNull { it.contains("BINDER_V8_OK") }
            ?: return ParsedBinderSelftest(false, 0, "", "")
        val tokens = line.trim().split(Regex("\\s+"))
        val map = HashMap<String, String>()
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        return ParsedBinderSelftest(
            ok = true,
            version = map["version"]?.toIntOrNull() ?: 0,
            ping = map["ping"].orEmpty(),
            check = map["check"].orEmpty(),
        )
    }

    data class ParsedSystemServerSelftest(
        val ok: Boolean,
        val handle: Int,
        val ping: String,
        val zygote: String,
        val amStart: String,
    )

    fun parseSystemServerSelftest(stdout: String): ParsedSystemServerSelftest {
        val line = stdout.lineSequence().firstOrNull { it.contains("SYSTEM_SERVER_OK") }
            ?: return ParsedSystemServerSelftest(false, 0, "", "", "")
        val tokens = line.trim().split(Regex("\\s+"))
        val map = HashMap<String, String>()
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        return ParsedSystemServerSelftest(
            ok = true,
            handle = map["handle"]?.toIntOrNull() ?: 0,
            ping = map["ping"].orEmpty(),
            zygote = map["zygote"].orEmpty(),
            amStart = map["am"].orEmpty(),
        )
    }

    data class ParsedArtSelftest(
        val ok: Boolean,
        val vm: String,
        val guestModel: String,
        val primes10k: Int,
        val sha256: String,
    )

    fun parseArtSelftest(stdout: String): ParsedArtSelftest {
        if (!stdout.contains("ART_DEX_OK")) {
            return ParsedArtSelftest(false, "", "", 0, "")
        }
        val kv = parseKeyValues(stdout)
        var primes = 0
        var sha = ""
        stdout.lineSequence().forEach { line ->
            line.trim().split(Regex("\\s+")).forEach { tok ->
                val eq = tok.indexOf('=')
                if (eq > 0) {
                    val k = tok.substring(0, eq)
                    val v = tok.substring(eq + 1)
                    if (k == "primes_10k") primes = v.toIntOrNull() ?: primes
                    if (k == "sha256") sha = v
                }
            }
        }
        val modelRaw = kv["guest_model"].orEmpty()
        val model = modelRaw.substringBefore(" milestone=").trim()
        return ParsedArtSelftest(
            ok = true,
            vm = kv["vm"].orEmpty(),
            guestModel = model,
            primes10k = primes,
            sha256 = sha,
        )
    }

    data class ParsedPmSandboxSelftest(
        val ok: Boolean,
        val install: String,
        val info: String,
        val uninstall: String,
    )

    fun parsePmSandboxSelftest(stdout: String): ParsedPmSandboxSelftest {
        val line = stdout.lineSequence().firstOrNull { it.contains("PM_SANDBOX_OK") }
            ?: return ParsedPmSandboxSelftest(false, "", "", "")
        val map = HashMap<String, String>()
        for (tok in line.trim().split(Regex("\\s+"))) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        return ParsedPmSandboxSelftest(
            ok = true,
            install = map["install"].orEmpty(),
            info = map["info"].orEmpty(),
            uninstall = map["uninstall"].orEmpty(),
        )
    }

    data class ParsedWmSelftest(
        val ok: Boolean,
        val open: String,
        val close: String,
    )

    fun parseWmSelftest(stdout: String): ParsedWmSelftest {
        val line = stdout.lineSequence().firstOrNull { it.contains("WM_SELFTEST_OK") || it.contains("WM_STACK_OK") }
            ?: return ParsedWmSelftest(false, "", "")
        val map = HashMap<String, String>()
        for (tok in line.trim().split(Regex("\\s+"))) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        return ParsedWmSelftest(
            ok = true,
            open = map["open"].orEmpty(),
            close = map["close"].orEmpty(),
        )
    }

    fun parseProperties(stdout: String): List<VmPropertyEntry> {
        return parseKeyValues(stdout)
            .entries
            .map { VmPropertyEntry(it.key, it.value) }
            .sortedBy { it.key }
    }
}
