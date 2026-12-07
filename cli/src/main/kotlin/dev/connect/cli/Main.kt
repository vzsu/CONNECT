package dev.connect.cli

import dev.connect.api.client.ApiException
import dev.connect.api.client.ConnectClient
import dev.connect.api.client.DaemonUnreachable
import dev.connect.api.client.SlowConsumer
import dev.connect.api.client.TokenUnavailable
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path
import kotlin.system.exitProcess

/** Exit codes are part of the interface (local-api-cli.md): scripts and agents branch on them. */
object Exit {
    const val OK = 0
    const val ERROR = 1
    const val USAGE = 2
    const val UNREACHABLE = 3
    const val DENIED = 4
}

/** Ends the command with [code]; [message] goes to stderr. */
class Fail(val code: Int, message: String) : Exception(message)

fun usage(msg: String): Nothing = throw Fail(Exit.USAGE, "error: $msg")

/** Where output goes and how to reach the daemon. Tests substitute all of it. */
class CliEnv(
    val out: PrintStream = System.out,
    val err: PrintStream = System.err,
    val home: Path = ConnectClient.defaultHome(),
    /** Progress bars only when a human is watching stderr. */
    val interactive: Boolean = System.console() != null,
    val readLine: () -> String? = { readlnOrNull() },
) {
    private var client: ConnectClient? = null
    fun api(): ConnectClient = client ?: ConnectClient.fromHome(home).also { client = it }
    fun close() { client?.close() }
}

/** Parsed command line for one command. */
class Args(val positionals: List<String>, private val options: Map<String, String>, private val flags: Set<String>) {
    fun flag(name: String) = name in flags
    fun opt(name: String): String? = options[name]
    fun arg(i: Int): String = positionals.getOrNull(i) ?: usage("missing argument")
    val json get() = flag("json")
}

/**
 * One `connect <noun> [verb]` command. [read] commands always accept `--json` — the rule that makes the CLI
 * agent-usable is enforced here rather than remembered per command.
 */
class Command(
    val path: List<String>,
    val synopsis: String,
    val help: String,
    val read: Boolean = false,
    val flags: Set<String> = emptySet(),
    val options: Set<String> = emptySet(),
    val args: IntRange = 0..0,
    val run: suspend Ctx.(Args) -> Unit,
) {
    val allFlags get() = flags + (if (read) setOf("json") else emptySet()) + "help"
    val name get() = path.joinToString(" ")
}

class Ctx(val env: CliEnv) {
    val api get() = env.api()
    val out get() = env.out
    val err get() = env.err
}

fun main(args: Array<String>) {
    // UTF-8 regardless of the console's code page: `--json | jq` needs it, and so do the status glyphs.
    val out = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, Charsets.UTF_8)
    val err = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.err), true, Charsets.UTF_8)
    exitProcess(runCli(args, CliEnv(out = out, err = err)))
}

/** Runs the CLI and returns the exit code instead of exiting — the entry point tests use. */
fun runCli(argv: Array<String>, env: CliEnv = CliEnv()): Int {
    try {
        if (argv.isEmpty() || argv[0] == "--help" || argv[0] == "-h" || argv[0] == "help") {
            env.out.println(overview()); return Exit.OK
        }
        val cmd = COMMANDS.filter { c -> c.path.size <= argv.size && c.path.indices.all { argv[it] == c.path[it] } }
            .maxByOrNull { it.path.size }
            ?: usage("unknown command '${argv[0]}' — see `connect --help`")
        val args = parse(cmd, argv.drop(cmd.path.size))
        if (args.flag("help")) { env.out.println(help(cmd)); return Exit.OK }
        runBlocking { Ctx(env).(cmd.run)(args) }
        return Exit.OK
    } catch (e: Fail) {
        if (!e.message.isNullOrEmpty()) env.err.println(e.message)
        return e.code
    } catch (e: DaemonUnreachable) {
        env.err.println("daemon not running — `connect daemon start`")
        return Exit.UNREACHABLE
    } catch (e: TokenUnavailable) {
        env.err.println("permission denied: cannot read the API token at ${e.path}")
        return Exit.DENIED
    } catch (e: ApiException) {
        val p = e.problem
        env.err.println("error: ${p.title}${p.detail?.let { " — $it" } ?: ""}")
        p.candidates?.takeIf { it.isNotEmpty() }?.let { env.err.println("  matches: " + it.joinToString(", ")) }
        return when {
            p.status == 401 || p.status == 403 -> Exit.DENIED
            p.type.endsWith("ambiguous-device") || p.status == 400 -> Exit.USAGE
            else -> Exit.ERROR
        }
    } catch (e: SlowConsumer) {
        env.err.println("error: the daemon dropped this stream because it was read too slowly")
        return Exit.ERROR
    } catch (e: java.io.IOException) {
        env.err.println("error: ${e.message}")
        return Exit.ERROR
    } finally {
        env.close()
    }
}

private fun parse(cmd: Command, rest: List<String>): Args {
    val pos = mutableListOf<String>()
    val opts = HashMap<String, String>()
    val flags = HashSet<String>()
    var i = 0
    var onlyPositional = false
    while (i < rest.size) {
        val a = rest[i]
        when {
            onlyPositional || !a.startsWith("--") || a == "-" -> pos += a
            a == "--" -> onlyPositional = true
            else -> {
                val name = a.removePrefix("--").substringBefore('=')
                val inline = a.substringAfter('=', "").takeIf { '=' in a }
                when (name) {
                    in cmd.allFlags -> flags += name
                    in cmd.options -> opts[name] = inline ?: rest.getOrNull(++i) ?: usage("--$name needs a value")
                    else -> usage("unknown option --$name for `connect ${cmd.name}` — see `connect ${cmd.name} --help`")
                }
            }
        }
        i++
    }
    if ("help" !in flags && pos.size !in cmd.args) {
        val most = if (cmd.args.last == Int.MAX_VALUE) "∞" else "${cmd.args.last}"
        val count = if (cmd.args.first == cmd.args.last) "${cmd.args.first}" else "${cmd.args.first}–$most"
        usage("`connect ${cmd.name}` takes $count argument(s)\nusage: connect ${cmd.synopsis}")
    }
    return Args(pos, opts, flags)
}

private fun help(c: Command) = buildString {
    appendLine("usage: connect ${c.synopsis}")
    appendLine()
    appendLine(c.help)
    if (c.read) appendLine("\n  --json    machine-readable output on stdout")
}

private fun overview() = buildString {
    appendLine("CONNECT — your devices as one machine. Drives the local daemon over its loopback API.")
    appendLine()
    COMMANDS.forEach { appendLine("  connect %-46s %s".format(it.synopsis, it.help.lineSequence().first())) }
    appendLine()
    appendLine("Exit codes: 0 ok · 1 error · 2 bad usage · 3 daemon unreachable · 4 permission denied")
}
