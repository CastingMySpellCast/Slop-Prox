package dev.proxmark.pocket.nativebridge

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * One long-running client process. Commands are queued until the client shows
 * its prompt, because a line sent while a command runs aborts that command.
 */
class Pm3Client(
    private val launcher: Pm3Launcher,
    private val columns: () -> Int = { 80 }
) {
    /** Called on the reader thread. */
    interface Listener {
        fun onEvent(event: Pm3Event) {}

        /** Output that arrives while no command is running, such as a reconnect message. */
        fun onIdleOutput(data: ByteArray) {}

        fun onExit(code: Int) {}
    }

    data class Exec(val status: Int, val exited: Boolean, val timedOut: Boolean = false)

    private class Run(val sink: (ByteArray) -> Unit) {
        var status = 0
        // a prompt only ends the command once its status came: a stray Enter
        // (a late cancel) makes the client print a prompt without one
        var reported = false
        var done = false
        var exited = false
    }

    private enum class State { STOPPED, STARTING, PROMPT, IDLE, BUSY }

    @Volatile var listener: Listener? = null
    @Volatile var connected = false
        private set
    @Volatile var capabilities: Pm3Capabilities? = null
        private set
    /** Last prompt without colors, such as "[usb] pm3". */
    @Volatile var prompt = ""
        private set
    @Volatile var exitCode: Int? = null
        private set

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val commands = ReentrantLock(true)
    private val writeLock = Any()
    private var state = State.STOPPED
    private var process: Process? = null
    private var current: Run? = null
    private var startup: Run? = null
    private val promptBytes = ByteArrayOutputStream()
    private var cancelRequested: Run? = null
    // counts cancel() and kill(), which also drop the commands still waiting their turn
    private var cancels = 0L

    val isRunning: Boolean get() = lock.withLock { state != State.STOPPED }
    val isBusy: Boolean get() = lock.withLock { current != null && current?.done == false }

    /** Starts the client if needed and waits for its first prompt. Startup output goes to [sink]. */
    @Throws(IOException::class)
    fun ensureStarted(sink: (ByteArray) -> Unit = {}, timeoutMs: Long = 120_000) {
        lock.withLock {
            if (state == State.IDLE || state == State.BUSY || (state == State.PROMPT && startup == null)) return
            if (state == State.STOPPED) {
                val secret = newMarkerSecret()
                val started = launcher.start(columns(), mapOf(PM3_APP_SECRET to secret))
                process = started
                state = State.STARTING
                connected = false
                capabilities = null
                prompt = ""
                exitCode = null
                val run = Run(sink)
                startup = run
                read(started, secret)
            }
            val run = startup ?: return
            if (!await(run, timeoutMs)) throw IOException("The Proxmark3 client did not start in time.")
            if (run.exited) throw IOException("The Proxmark3 client exited (${exitCode ?: "?"}) while starting.")
        }
    }

    /**
     * Runs one command line (';' separates several) and returns once the client
     * is ready again. [timeoutMs] 0 waits as long as the command takes.
     */
    @Throws(IOException::class)
    fun execute(command: String, sink: (ByteArray) -> Unit, timeoutMs: Long = 0): Exec {
        val line = sanitize(command)
        // the client runs nothing and reports no status for an empty line
        if (line.all { it == ';' || it.isWhitespace() }) return Exec(0, exited = false)
        if (hasQuotedSeparator(line)) return Exec(REFUSED, exited = false)
        val asked = lock.withLock { cancels }
        commands.lock()
        try {
            if (lock.withLock { cancels != asked }) return Exec(ABORTED, exited = false)
            ensureStarted(sink)
            val run = Run(sink)
            lock.withLock {
                while (state != State.IDLE && state != State.STOPPED) changed.await()
                if (cancels != asked) return Exec(ABORTED, exited = false)
                if (state == State.STOPPED) return Exec(EXITED, exited = true)
                current = run
                cancelRequested = null
                state = State.BUSY
            }
            write((line + "\n").toByteArray(Charsets.UTF_8))
            val finished = lock.withLock { await(run, timeoutMs) }
            return Exec(if (run.exited) EXITED else run.status, run.exited, timedOut = !finished)
        } finally {
            commands.unlock()
        }
    }

    /** Raw input for a running command that asks a question. */
    fun sendInput(text: String): Boolean {
        if (!isBusy) return false
        return write((sanitize(text.trimEnd('\r', '\n')) + "\n").toByteArray(Charsets.UTF_8))
    }

    /** Presses Enter for a running command, which most of them take as "stop". */
    fun interrupt() {
        if (isBusy) write("\n".toByteArray())
    }

    /** The first call presses Enter like on the desktop; a second one for the same command kills the client. */
    fun cancel() {
        val force = lock.withLock {
            cancels++
            val run = current
            when {
                run == null || run.done -> return
                cancelRequested === run -> true
                else -> {
                    cancelRequested = run
                    false
                }
            }
        }
        if (force) kill() else write("\n".toByteArray())
    }

    /** Waits until no command runs. */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (current?.done == false) {
                val left = deadline - System.nanoTime()
                if (left <= 0) return false
                changed.awaitNanos(left)
            }
        }
        return true
    }

    /** Stops the client without blocking. The next command starts a new one, offline. */
    fun kill() {
        // forget it at once, so a command sent right now starts a fresh client
        val running = lock.withLock {
            cancels++
            val alive = process ?: return
            stopped(EXITED)
            alive
        }
        running.destroy()
        thread(name = "pm3-reap", isDaemon = true) {
            if (!running.waitFor(2, TimeUnit.SECONDS)) running.destroyForcibly()
        }
        listener?.onExit(EXITED)
    }

    // lock is held
    private fun stopped(code: Int) {
        process = null
        state = State.STOPPED
        connected = false
        capabilities = null
        exitCode = code
        for (run in listOfNotNull(startup, this.current)) {
            run.exited = true
            run.done = true
        }
        startup = null
        this.current = null
        changed.signalAll()
    }

    private fun write(data: ByteArray): Boolean = synchronized(writeLock) {
        val output = lock.withLock { process }?.outputStream ?: return false
        try {
            output.write(data)
            output.flush()
            true
        } catch (_: IOException) {
            false
        }
    }

    // lock is held
    private fun await(run: Run, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) {
            while (!run.done) changed.await()
            return true
        }
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!run.done) {
            if (left <= 0) return false
            left = changed.awaitNanos(left)
        }
        return true
    }

    private fun read(started: Process, secret: String) {
        val isCurrent = { lock.withLock { process === started } }
        val parser = Pm3OutputParser(
            secret,
            { data, start, length -> if (isCurrent()) onBytes(data, start, length) },
            { event -> if (isCurrent()) onEvent(event) }
        )
        thread(name = "pm3-output", isDaemon = true) {
            val buffer = ByteArray(16 * 1024)
            try {
                val input = started.inputStream
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    parser.feed(buffer, n)
                }
            } catch (_: IOException) {
                // the process was destroyed
            }
            val code = runCatching { started.waitFor() }.getOrDefault(-1)
            lock.withLock {
                if (process !== started) return@thread // killed
                stopped(code)
            }
            listener?.onExit(code)
        }
    }

    private fun onBytes(data: ByteArray, start: Int, length: Int) {
        if (length <= 0) return
        var sink: ((ByteArray) -> Unit)? = null
        var bytes: ByteArray? = null
        lock.withLock {
            if (state == State.PROMPT) {
                promptBytes.write(data, start, length)
                val raw = promptBytes.toByteArray()
                // one char per byte, so that match positions are byte positions
                val end = PROMPT_END.find(String(raw, Charsets.ISO_8859_1)) ?: return@withLock
                val head = String(raw, 0, end.range.first, Charsets.UTF_8)
                promptReady(ANSI.replace(head, "").trim())
                // other threads print around the prompt, such as a lost link
                val before = head.substring(0, head.lastIndexOf('\n') + 1)
                val after = raw.copyOfRange(end.range.last + 1, raw.size)
                val other = before.toByteArray(Charsets.UTF_8) + after
                if (other.any { it > ' '.code }) bytes = other
            } else {
                bytes = data.copyOfRange(start, start + length)
                sink = (current ?: startup)?.sink
            }
        }
        val out = bytes ?: return
        val target = sink
        if (target != null) target(out) else listener?.onIdleOutput(out)
    }

    // lock is held
    private fun promptReady(label: String) {
        prompt = label.substringAfterLast('\n').trim()
        connected = !prompt.startsWith("[offline")
        if (!connected) capabilities = null
        startup?.let {
            it.done = true
            startup = null
        }
        val run = current
        if (run != null && !run.reported) {
            state = State.BUSY
        } else {
            state = State.IDLE
            run?.done = true
            current = null
        }
        changed.signalAll()
    }

    private fun onEvent(event: Pm3Event) {
        lock.withLock {
            when (event) {
                Pm3Event.Prompt -> {
                    promptBytes.reset()
                    state = State.PROMPT
                }
                is Pm3Event.Status -> current?.let {
                    it.reported = true
                    if (it.status == 0) it.status = event.code
                }
                is Pm3Event.Device -> {
                    connected = true
                    capabilities = event.capabilities
                }
                else -> {}
            }
        }
        listener?.onEvent(event)
    }

    companion object {
        /** Status of a command whose client process ended. */
        const val EXITED = -1000
        private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
        private val PROMPT_END = Regex(" (?:\u001B\\[[0-9;]*m)*-->(?:\u001B\\[[0-9;]*m)* ")

        /** Status of a command dropped by cancel() before it was sent (PM3_EOPABORTED). */
        const val ABORTED = -5

        /** Status of a line the client would have read as more commands than were meant. */
        const val REFUSED = -1001

        // the client splits a line at every ';', inside quotes too
        private fun hasQuotedSeparator(line: String): Boolean {
            var quoted = false
            for (c in line) {
                if (c == '"') quoted = !quoted
                if (c == ';' && quoted) return true
            }
            return false
        }

        // control characters would act on the terminal: ^C, ^Z, ^\
        fun sanitize(command: String): String = buildString(command.length) {
            for (c in command) {
                when {
                    c == '\n' -> append(';')
                    c == '\t' -> append(c)
                    c.isISOControl() -> {}
                    else -> append(c)
                }
            }
        }
    }
}
