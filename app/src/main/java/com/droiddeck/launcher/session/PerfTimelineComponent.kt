package com.droiddeck.launcher.session

import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.hud.HudFrames
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * Once a second writes one line to perf-timeline.csv in the session folder: the game's frames that
 * second (fps, frame times as gamescope sees them), what the game, the Vulkan bridge server and
 * gamescope spent the CPU on (by thread name), CPU and GPU clocks, free memory. Only reads small
 * files from /proc and /sys, so it costs almost nothing. A source that cannot be read leaves its
 * column empty.
 *
 * "pct" is a share of ONE core: 100 = one core fully busy, 250 = two and a half cores.
 */
class PerfTimelineComponent(private val file: File) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var writer: BufferedWriter? = null
    private val lastProc = HashMap<Int, Long>()
    private val lastTask = HashMap<Int, Long>()
    private var lastMs = 0L
    private var startMs = 0L
    private var lines = 0
    private var ownLast = -1L
    private var frameHandle = 0L
    private var nextOpenMs = 0L
    private val frameTimes = LongArray(HudFrames.CAPACITY)
    private val frameStamps = LongArray(HudFrames.CAPACITY)
    private var gamePid = 0
    private var busyBefore = false
    private var quietSec = 0
    private val stallFile = File(file.parentFile, "stall.txt")
    private var ioPid = 0
    private var lastRchar = -1L
    private var lastReadBytes = -1L

    override fun start() {
        running = true
        thread = Thread({
            val opened = try {
                file.parentFile?.mkdirs()
                writer = BufferedWriter(FileWriter(file, true))
                writer?.write("# perf-timeline: one line per second; pct = share of one core (100 = one core busy)\n")
                writer?.write("# t_s,game,game_cpu_pct,game_top_threads,top_processes,little_mhz,big_mhz,gpu_busy,gpu_mhz,mem_avail_mb,mem_psi_some10,logger_cpu_pct,fps,ft_p50_ms,ft_max_ms,server_threads,gamescope_threads,game_rchar_mb_s,game_read_mb_s\n")
                writer?.flush()
                true
            } catch (e: Exception) {
                Log.w(TAG, "perf-timeline: cannot open ${file.path}: ${e.message}")
                false
            }
            if (opened) {
                startMs = SystemClock.elapsedRealtime()
                lastMs = startMs
                try { sample(true) } catch (e: Exception) { Log.w(TAG, "perf-timeline: ${e.message}") }
                while (running && lines < MAX_LINES) {
                    try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                    if (!running) break
                    try { sample(false) } catch (e: Exception) { Log.w(TAG, "perf-timeline: ${e.message}") }
                }
                try { writer?.close() } catch (e: Exception) {}
                writer = null
                if (frameHandle != 0L) {
                    try { HudFrames.nativeClose(frameHandle) } catch (e: Throwable) {}
                    frameHandle = 0L
                }
            }
        }, "perf-timeline").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    private class Proc(val pid: Int, val name: String, val delta: Long)

    private fun sample(first: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val dtSec = ((now - lastMs).coerceAtLeast(1L)) / 1000.0
        lastMs = now

        val own = cpuTicks(File("/proc/self/task/" + android.os.Process.myTid() + "/stat"))
        val ownPct = if (own != null && ownLast >= 0 && !first) pct(own - ownLast, dtSec).toString() else ""
        if (own != null) ownLast = own

        val procs = ArrayList<Proc>()
        val seen = HashSet<Int>()
        val pids = File("/proc").list() ?: emptyArray()
        for (name in pids) {
            val pid = name.toIntOrNull() ?: continue
            val ticks = cpuTicks(File("/proc/$pid/stat")) ?: continue
            seen.add(pid)
            val before = lastProc.put(pid, ticks)
            if (first || before == null) continue
            val delta = (ticks - before).coerceAtLeast(0L)
            val comm = readText(File("/proc/$pid/comm"))?.trim().orEmpty()
            procs.add(Proc(pid, comm, delta))
        }
        lastProc.keys.retainAll(seen)

        val seenTasks = HashSet<Int>()
        val game = procs.filter { it.name !in SKIP && (it.name.endsWith(".exe") || (it.delta > 0 && cmdHasExe(it.pid))) }.maxByOrNull { it.delta }
        val server = procs.filter { it.name.startsWith("libvkbridge") }.maxByOrNull { it.delta }
        val comp = procs.filter { it.name.startsWith("gamescope") }.maxByOrNull { it.delta }
        val threads = if (game != null) threadsOf(game.pid, dtSec, seenTasks) else ""
        val serverThreads = if (server != null) threadsOf(server.pid, dtSec, seenTasks) else ""
        val compThreads = if (comp != null) threadsOf(comp.pid, dtSec, seenTasks) else ""
        lastTask.keys.retainAll(seenTasks)
        watchStall(game, server, comp, dtSec)
        val io = ioColumns(game, dtSec)

        val top = procs.sortedByDescending { it.delta }.take(4).filter { it.delta > 0 }
            .joinToString(";") { "${it.name.replace(',', '_').replace(';', '_')}:${pct(it.delta, dtSec)}" }

        val gpuBusy = readText(File("/sys/kernel/gpu/gpu_busy"))?.trim()?.filter { it.isDigit() }.orEmpty()
        val gpuMhz = readText(File("/sys/kernel/gpu/gpu_clock"))?.trim()?.filter { it.isDigit() }.orEmpty()
        val frames = pollFrames(now)
        val line = listOf(
            "%.0f".format(java.util.Locale.US, (now - startMs) / 1000.0),
            game?.name.orEmpty(),
            game?.let { pct(it.delta, dtSec).toString() }.orEmpty(),
            threads,
            top,
            freqMhz("policy0", 0),
            freqMhz("policy4", 4),
            gpuBusy,
            gpuMhz,
            memAvailableMb(),
            psiSome10(),
            ownPct,
            frames,
            serverThreads,
            compThreads,
            io,
        ).joinToString(",")
        writer?.write(line + "\n")
        writer?.flush()
        lines++
    }

    // MB per second the game process reads: rchar = everything it asked the kernel to read (also
    // from the file cache), read = what really came from the storage.
    private fun ioColumns(game: Proc?, dtSec: Double): String {
        if (game == null) return ","
        val text = readText(File("/proc/${game.pid}/io")) ?: return ","
        var rchar = -1L
        var readB = -1L
        for (l in text.lineSequence()) {
            if (l.startsWith("rchar:")) rchar = l.filter { it.isDigit() }.toLongOrNull() ?: -1L
            if (l.startsWith("read_bytes:")) readB = l.filter { it.isDigit() }.toLongOrNull() ?: -1L
        }
        val same = ioPid == game.pid && lastRchar >= 0 && lastReadBytes >= 0
        val a = if (same && rchar >= 0) "%.1f".format(java.util.Locale.US, (rchar - lastRchar).coerceAtLeast(0L) / 1048576.0 / dtSec) else ""
        val b = if (same && readB >= 0) "%.1f".format(java.util.Locale.US, (readB - lastReadBytes).coerceAtLeast(0L) / 1048576.0 / dtSec) else ""
        ioPid = game.pid
        lastRchar = rchar
        lastReadBytes = readB
        return "$a,$b"
    }

    // Watches for the game going quiet: it was busy (50% of a core or more), then stays under 15%
    // for 3 seconds. Then writes what every thread of the game, the bridge server and gamescope is
    // doing into stall.txt (again after 10 s and 30 s, to see if anything changes).
    private fun watchStall(game: Proc?, server: Proc?, comp: Proc?, dtSec: Double) {
        val gp = if (game != null) pct(game.delta, dtSec) else -1L
        if (game != null && gp >= 50) {
            gamePid = game.pid
            busyBefore = true
            quietSec = 0
            return
        }
        if (!busyBefore || gamePid == 0) return
        if (!File("/proc/$gamePid").exists()) {
            try { stallFile.appendText("=== game process $gamePid is gone (t=" + (SystemClock.elapsedRealtime() - startMs) / 1000 + " s)\n") } catch (e: Exception) {}
            busyBefore = false
            return
        }
        if (gp > 14) {
            quietSec = 0
            return
        }
        quietSec++
        if (quietSec == 3 || quietSec == 10 || quietSec == 30) dumpStall(quietSec, server, comp)
    }

    private fun dumpStall(sec: Int, server: Proc?, comp: Proc?) {
        val sb = StringBuilder()
        sb.append("=== game quiet for ").append(sec).append(" s, at t=")
            .append((SystemClock.elapsedRealtime() - startMs) / 1000).append(" s\n")
        sb.append("exit info: ").append(exitInfo(gamePid)).append('\n')
        sb.append("oom_score_adj: ").append(readText(File("/proc/$gamePid/oom_score_adj"))?.trim() ?: "no access")
            .append(", oom_score: ").append(readText(File("/proc/$gamePid/oom_score"))?.trim() ?: "no access").append('\n')
        dumpProc(sb, "game", gamePid)
        if (server != null) dumpProc(sb, "server", server.pid)
        if (comp != null) dumpProc(sb, "gamescope", comp.pid)
        for (name in listOf("cpu", "io", "memory")) {
            val text = readText(File("/proc/pressure/$name"))?.replace('\n', ' ') ?: "no access"
            sb.append("pressure ").append(name).append(": ").append(text).append('\n')
        }
        try { stallFile.appendText(sb.toString()) } catch (e: Exception) {}
    }

    // How the process ended, from field 52 of /proc/<pid>/stat: signal 9 = killed from outside,
    // 11 = crashed (segfault), 6 = abort, code = the number the program quit with.
    private fun exitInfo(pid: Int): String {
        val stat = readText(File("/proc/$pid/stat")) ?: return "no /proc/$pid/stat"
        val close = stat.lastIndexOf(')')
        if (close < 0) return "bad stat"
        val parts = stat.substring(close + 2).trim().split(' ')
        val state = parts.getOrNull(0) ?: "?"
        val ec = parts.getOrNull(49)?.toLongOrNull()
        val dec = if (ec == null) "n/a" else "raw=$ec signal=${ec and 0x7f} code=${(ec shr 8) and 0xff}"
        return "state=$state exit_code: $dec"
    }

    // For every thread: name, state (R running, S sleeping, D waiting for disk, T stopped),
    // where in the kernel it sleeps (wchan) and the full syscall line (the futex address it waits
    // on shows which threads wait for the same thing).
    private fun dumpProc(sb: StringBuilder, label: String, pid: Int) {
        sb.append("-- ").append(label).append(" pid ").append(pid).append('\n')
        val status = readText(File("/proc/$pid/status"))
        status?.lineSequence()
            ?.filter { it.startsWith("State:") || it.startsWith("VmRSS:") || it.startsWith("Threads:") || it.startsWith("PPid:") || it.startsWith("SigPnd:") || it.startsWith("ShdPnd:") }
            ?.forEach { sb.append(it).append('\n') }
        val tids = File("/proc/$pid/task").list() ?: return
        for (t in tids.sortedBy { it.toIntOrNull() ?: 0 }) {
            val base = "/proc/$pid/task/$t/"
            val stat = readText(File(base + "stat")) ?: continue
            val close = stat.lastIndexOf(')')
            if (close < 0) continue
            val state = stat.getOrNull(close + 2) ?: '?'
            val name = readText(File(base + "comm"))?.trim().orEmpty()
            val wchan = readText(File(base + "wchan"))?.trim().orEmpty()
            val sys = readText(File(base + "syscall"))?.trim().orEmpty()
            sb.append(t).append(' ').append(name).append(' ').append(state)
                .append(" wchan=").append(wchan).append(" syscall=").append(sys).append('\n')
        }
    }

    // The 4 busiest threads of a process as "name:pct;name:pct". Thread names are the ones the
    // program gave them (dxvk-cs, dxvk-queue, vkb-present ...), so a stage that is a whole core
    // busy stands out.
    private fun threadsOf(pid: Int, dtSec: Double, seenTasks: HashSet<Int>): String {
        val tasks = ArrayList<Pair<Int, Long>>()
        val tids = File("/proc/$pid/task").list() ?: return ""
        for (t in tids) {
            val tid = t.toIntOrNull() ?: continue
            val ticks = cpuTicks(File("/proc/$pid/task/$tid/stat")) ?: continue
            seenTasks.add(tid)
            val before = lastTask.put(tid, ticks) ?: continue
            tasks.add(tid to (ticks - before).coerceAtLeast(0L))
        }
        return tasks.sortedByDescending { it.second }.take(4).filter { it.second > 0 }.joinToString(";") { (tid, d) ->
            val n = readText(File("/proc/$pid/task/$tid/comm"))?.trim().orEmpty().replace(',', '_').replace(';', '_')
            "$n:${pct(d, dtSec)}"
        }
    }

    // Frames gamescope took from the game since the last second: "fps,p50 ms,max ms" (3 columns).
    private fun pollFrames(nowMs: Long): String {
        if (frameHandle == 0L) {
            if (nowMs < nextOpenMs) return ",,"
            nextOpenMs = nowMs + 3000L
            val path = try { File(LinuxRuntime.rootDir(app()), HudFrames.PATH).path } catch (e: Throwable) { null }
            frameHandle = if (path == null) 0L else try { HudFrames.nativeOpen(path) } catch (e: Throwable) { 0L }
            if (frameHandle == 0L) return ",,"
            try { HudFrames.nativePoll(frameHandle, frameTimes, frameStamps) } catch (e: Throwable) {}
            return ",,"
        }
        val n = try { HudFrames.nativePoll(frameHandle, frameTimes, frameStamps) } catch (e: Throwable) { -1 }
        if (n < 0) {
            try { HudFrames.nativeClose(frameHandle) } catch (e: Throwable) {}
            frameHandle = 0L
            return ",,"
        }
        if (n == 0) return "0,,"
        val sorted = frameTimes.copyOfRange(0, n).also { it.sort() }
        val p50 = sorted[n / 2] / 1_000_000.0
        val max = sorted[n - 1] / 1_000_000.0
        return "$n,${"%.1f".format(java.util.Locale.US, p50)},${"%.1f".format(java.util.Locale.US, max)}"
    }

    private fun pct(deltaTicks: Long, dtSec: Double): Long = Math.round(deltaTicks / dtSec)

    private fun freqMhz(policy: String, cpu: Int): String {
        val khz = readText(File("/sys/devices/system/cpu/cpufreq/$policy/scaling_cur_freq"))
            ?: readText(File("/sys/devices/system/cpu/cpu$cpu/cpufreq/scaling_cur_freq"))
            ?: return ""
        return khz.trim().toLongOrNull()?.let { (it / 1000).toString() }.orEmpty()
    }

    private fun memAvailableMb(): String {
        val text = readText(File("/proc/meminfo")) ?: return ""
        for (l in text.lineSequence()) {
            if (l.startsWith("MemAvailable:")) {
                return l.filter { it.isDigit() }.toLongOrNull()?.let { (it / 1024).toString() }.orEmpty()
            }
        }
        return ""
    }

    private fun psiSome10(): String {
        val text = readText(File("/proc/pressure/memory")) ?: return ""
        val some = text.lineSequence().firstOrNull { it.startsWith("some") } ?: return ""
        return some.split(' ').firstOrNull { it.startsWith("avg10=") }?.removePrefix("avg10=").orEmpty()
    }

    companion object {
        private const val TAG = "SessionService"
        private const val PERIOD_MS = 1000L
        private const val MAX_LINES = 20_000
        private val SKIP = setOf(
            "explorer.exe", "services.exe", "winedevice.exe", "plugplay.exe", "svchost.exe",
            "rpcss.exe", "conhost.exe", "steam.exe", "steamwebhelper.exe", "wineboot.exe",
            "start.exe", "tabtip.exe", "gldriverquery.exe", "crashhandler.exe", "rundll32.exe", "lsass.exe", "iexplore.exe",
        )

        private fun readText(f: File): String? = try { f.readText() } catch (e: Exception) { null }
        private fun cmdHasExe(pid: Int): Boolean {
    val c = readText(File("/proc/$pid/cmdline")) ?: return false
    return c.contains(".exe", ignoreCase = true) && !c.contains("steam.exe", ignoreCase = true) && !c.contains("steamwebhelper", ignoreCase = true)
        }

        // utime + stime (fields 14 and 15 of /proc/<pid>/stat, counted after the closing ')' of the name).
        private fun cpuTicks(f: File): Long? {
            val text = readText(f) ?: return null
            val close = text.lastIndexOf(')')
            if (close < 0) return null
            val parts = text.substring(close + 2).split(' ')
            if (parts.size < 13) return null
            val u = parts[11].toLongOrNull() ?: return null
            val s = parts[12].toLongOrNull() ?: return null
            return u + s
        }
    }
}
