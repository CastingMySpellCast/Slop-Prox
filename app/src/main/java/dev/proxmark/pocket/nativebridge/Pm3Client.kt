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
 *
 * Input typed for a running command that the command does not read is run by the
 * client as commands of its own once it ends, like on the desktop. A command that
 * was sent input therefore only ends once a remark sent after it has come back, so
 * that nothing left over is taken for part of the next command.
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

    private class Run(val line: String, val sink: (ByteArray) -> Unit) {
        // the command runs a script that reads lines, which Enter would answer
        var readsLines = false
        var status = 0
        // a prompt only ends the command once its status came: a stray Enter
        // (a late cancel) makes the client print a prompt without one
        var reported = false
        var done = false
        var exited = false
        // the output printed last, to see whether the command is asking something
        val tail = StringBuilder()
        // when the last of it came
        var printedAt = 0L
        // a question was answered, so more may follow that an Enter would answer too
        var answered = false
        // input was sent that the command may not have read
        var unread = false
        // some of it was arrow or Esc keys, which end no line
        var rawKeys = false
        // the command is over, what runs now is what was typed and not read
        var draining = false
        // the remark that shows the client has got through that
        var mark: String? = null
        var markPending = false
        var marked = false
        // output held back until it is known not to be that remark
        val held = ByteArrayOutputStream()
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
    // counts output and events, to tell when nothing more happens
    private var activity = 0L
    private var marks = 0

    val isRunning: Boolean get() = lock.withLock { state != State.STOPPED }
    val isBusy: Boolean get() = lock.withLock { current != null && current?.done == false }

    /** What the running command is waiting for, or null. */
    val inputPrompt: InputPrompt? get() = lock.withLock { current?.takeIf { !it.markPending }?.let(::asked) }

    /** Whether a typed line would be read: the command is a script, or it shows a question. */
    val takesText: Boolean get() = lock.withLock { current?.let(::readsLines) == true }

    /** Starts the client if needed and waits for its first prompt. Startup output goes to [sink]. */
    @Throws(IOException::class)
    fun ensureStarted(sink: (ByteArray) -> Unit = {}, timeoutMs: Long = 120_000) {
        val late = lock.withLock {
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
                val run = Run("", sink)
                startup = run
                read(started, secret)
            }
            val run = startup ?: return
            if (await(run, timeoutMs)) {
                if (run.exited) throw IOException("The Proxmark3 client exited (${exitCode ?: "?"}) while starting.")
                return
            }
            run
        }
        // left running, one that hangs while starting would hold up every command after it
        kill(late)
        throw IOException("The Proxmark3 client did not start in time.")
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
            val run = Run(line, sink)
            run.readsLines = InputPrompts.readsTypedLines(line, launcher.userDir, launcher.shareDir)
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

    /**
     * One line of input for a running command, Enter alone when empty. Text is refused
     * when nothing would read it: the client would run it as a command afterwards.
     */
    fun sendInput(text: String): Boolean {
        val line = sanitize(text.trimEnd('\r', '\n').replace('\n', ' '))
        return send(line + "\n", unread = line.isNotEmpty())
    }

    /** A key for a running command. Arrows and Esc are only taken by a command that reads them. */
    fun sendKey(key: Pm3Key): Boolean =
        if (key == Pm3Key.ENTER) sendInput("") else send(key.bytes, unread = true, rawKey = true)

    private fun send(data: String, unread: Boolean, rawKey: Boolean = false): Boolean =
        // held over the write, so nothing of ours can get in front of the input
        synchronized(writeLock) {
            val taken = lock.withLock {
                val run = current
                // nothing may get in behind the remark, it would be left over itself
                if (run == null || run.done || run.markPending) return@withLock false
                if (rawKey && !InputPrompts.readsArrowKeys(run.line)) return@withLock false
                if (!rawKey && unread && !readsLines(run)) return@withLock false
                run.answered = run.answered || asks(run)
                run.unread = run.unread || unread
                run.rawKeys = run.rawKeys || rawKey
                run.tail.setLength(0)
                true
            }
            taken && write(data.toByteArray(Charsets.UTF_8))
        }

    /** Whether Enter would answer the running command's question rather than stop it. */
    val enterAnswers: Boolean get() = lock.withLock { current?.let(::answers) == true }

    /**
     * Presses Enter for a running command, which most of them take as "stop". One that
     * asks questions is stopped with the client instead, so that nothing is answered
     * for the user.
     */
    fun interrupt() {
        if (!isBusy) return
        if (enterAnswers) kill() else write("\n".toByteArray())
    }

    /**
     * The first call presses Enter like on the desktop; a second one for the same command
     * kills the client. So does the first, for a command that asks questions: an Enter
     * would answer one, such as "Press Enter to write the next card".
     */
    fun cancel() {
        val force = lock.withLock {
            cancels++
            val run = current
            when {
                run == null || run.done -> return
                // a `!` shell program never reads the Enter a stop sends
                cancelRequested === run || answers(run) || run.line.startsWith("!") -> true
                else -> {
                    cancelRequested = run
                    false
                }
            }
        }
        if (force) kill() else write("\n".toByteArray())
    }

    // lock is held
    private fun answers(run: Run): Boolean =
        !run.done && (!run.draining && run.readsLines || run.answered || asks(run))

    // lock is held. Whether a question stands, for what an Enter would do: Lua's print
    // writes its text and its end of line apart, so a merely unfinished line has to stay so.
    private fun asks(run: Run): Boolean =
        !run.done && InputPrompts.detect(
            run.tail.toString(),
            if (run.draining) "" else run.line,
            anyOpenLine = System.nanoTime() - run.printedAt >= TimeUnit.MILLISECONDS.toNanos(InputPrompts.SETTLE_MS)
        ) != null

    // lock is held
    private fun readsLines(run: Run): Boolean =
        !run.done && !run.markPending &&
            (!run.draining && (InputPrompts.isScript(run.line) || InputPrompts.isShell(run.line)) ||
                asked(run) != null)

    // lock is held
    private fun asked(run: Run): InputPrompt? =
        if (run.done) null
        // after the command itself, what runs is whatever was typed
        else InputPrompts.detect(run.tail.toString(), if (run.draining) "" else run.line)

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

    /** Drops the commands still waiting their turn; the running one is left alone. */
    fun dropQueued() {
        lock.withLock { cancels++ }
    }

    /** Stops the client without blocking. The next command starts a new one, offline. */
    fun kill() {
        kill(null)
    }

    /** [hung] limits this to the start that was waited for: another may be under way by now. */
    private fun kill(hung: Run?) {
        // forget it at once, so a command sent right now starts a fresh client
        val running = lock.withLock {
            if (hung != null && startup !== hung) return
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
        var chunk = data.copyOfRange(start, start + length)
        var sink: ((ByteArray) -> Unit)? = null
        var bytes: ByteArray? = null
        lock.withLock {
            activity++
            if (state == State.PROMPT) {
                promptBytes.write(chunk)
                val raw = promptBytes.toByteArray()
                // one char per byte, so that match positions are byte positions
                val end = PROMPT_END.find(String(raw, Charsets.ISO_8859_1)) ?: return@withLock
                val head = String(raw, 0, end.range.first, Charsets.UTF_8)
                promptReady(ANSI.replace(head, "").trim())
                // other threads print around the prompt, such as a lost link
                val before = head.substring(0, head.lastIndexOf('\n') + 1)
                val after = raw.copyOfRange(end.range.last + 1, raw.size)
                chunk = before.toByteArray(Charsets.UTF_8) + after
                if (chunk.none { it > ' '.code }) return@withLock
                // while typed lines are still being run, this is that command's output too
                if (current?.draining != true) {
                    bytes = chunk
                    return@withLock
                }
                activity++
            }
            val run = current
            bytes = if (run?.mark != null) run.withoutMark(chunk) else chunk
            run?.remember(bytes!!)
            sink = (run ?: startup)?.sink
        }
        val out = bytes?.takeIf { it.isNotEmpty() } ?: return
        val target = sink
        if (target != null) target(out) else listener?.onIdleOutput(out)
    }

    private fun Run.remember(data: ByteArray) {
        printedAt = System.nanoTime()
        tail.append(String(data, Charsets.UTF_8))
        if (tail.length > TAIL_CHARS) tail.delete(0, tail.length - TAIL_CHARS)
    }

    // the output without the lines of the remark that marks the end of unread input
    private fun Run.withoutMark(data: ByteArray): ByteArray {
        held.write(data)
        val pending = held.toByteArray()
        held.reset()
        val out = ByteArrayOutputStream()
        var lineStart = 0
        for (i in pending.indices) {
            if (pending[i] != '\n'.code.toByte()) continue
            val text = String(pending, lineStart, i - lineStart, Charsets.UTF_8)
            if (MARK_PREFIX !in text) out.write(pending, lineStart, i + 1 - lineStart)
            else if (mark!! in text) marked = true
            lineStart = i + 1
        }
        // an unfinished line is kept only while it could still be the remark
        val rest = String(pending, lineStart, pending.size - lineStart, Charsets.UTF_8)
        if (ANSI.replace(rest, "").startsWith("[+]") || MARK_PREFIX in rest) {
            held.write(pending, lineStart, pending.size - lineStart)
        } else {
            out.write(pending, lineStart, pending.size - lineStart)
        }
        return out.toByteArray()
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
        when {
            run == null -> state = State.IDLE
            !run.reported -> state = State.BUSY
            (run.unread || run.draining) && !run.marked -> {
                if (!run.draining) {
                    run.draining = true
                    run.answered = false
                    run.tail.setLength(0)
                    // one Enter stops what was typed, as for any command
                    if (cancelRequested === run) cancelRequested = null
                }
                run.markPending = false
                state = State.BUSY
                markWhenQuiet(run)
            }
            else -> {
                state = State.IDLE
                // before execute() can return: what was held back for the remark
                if (run.held.size() > 0) run.sink(run.held.toByteArray())
                run.done = true
                current = null
            }
        }
        changed.signalAll()
    }

    // lock is held. When nothing happens after a prompt, the client is waiting for a line.
    private fun markWhenQuiet(run: Run) {
        val since = activity
        thread(name = "pm3-sync", isDaemon = true) {
            Thread.sleep(QUIET_MS)
            synchronized(writeLock) {
                val line = lock.withLock {
                    if (current !== run || activity != since) return@thread
                    run.mark = "$MARK_PREFIX${++marks}"
                    run.markPending = true
                    // unread arrows would otherwise become part of the line
                    val own = if (run.rawKeys) "\n" else ""
                    run.rawKeys = false
                    "${own}rem ${run.mark}\n"
                }
                write(line.toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun onEvent(event: Pm3Event) {
        lock.withLock {
            activity++
            when (event) {
                Pm3Event.Prompt -> {
                    promptBytes.reset()
                    state = State.PROMPT
                }
                // what runs after the command is not part of its result
                is Pm3Event.Status -> current?.takeIf { !it.draining }?.let {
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
        private const val TAIL_CHARS = 4096
        private const val MARK_PREFIX = "pm3app-input-"
        private const val QUIET_MS = 500L
        private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
        private val PROMPT_END = Regex(" (?:\u001B\\[[0-9;]*m)*-->(?:\u001B\\[[0-9;]*m)* ")

        /** Status of a command dropped by cancel() before it was sent (PM3_EOPABORTED). */
        const val ABORTED = -5

        /** Status of a line the client would have read as more commands than were meant. */
        const val REFUSED = -1001

        /**
         * The quote left open after [c], which follows [previous]. The client's argument parser
         * takes either kind of quote where a word begins, so an apostrophe inside a word, as in
         * "it's", is only a letter.
         */
        internal fun quoteAfter(open: Char?, previous: Char?, c: Char): Char? = when {
            open != null -> open.takeIf { c != it }
            c == '"' -> c
            c == '\'' && (previous == null || previous.isWhitespace() || previous == ';' || previous == '=') -> c
            else -> null
        }

        // the client splits a line at every ';', inside quotes too
        private fun hasQuotedSeparator(line: String): Boolean {
            var quote: Char? = null
            for (i in line.indices) {
                quote = quoteAfter(quote, line.getOrNull(i - 1), line[i])
                if (line[i] == ';' && quote != null) return true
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
