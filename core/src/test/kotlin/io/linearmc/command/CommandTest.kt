package io.linearmc.command

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.config.WorldValues
import io.linearmc.convert.AnvilFile
import io.linearmc.convert.From
import io.linearmc.flush.FolderFlush
import io.linearmc.flush.FolderSnapshot
import io.linearmc.layout.Golden
import io.linearmc.layout.Layout
import io.linearmc.layout.LayoutReader
import io.linearmc.region.ChunkKey
import io.linearmc.region.LinearRegion
import io.linearmc.region.RegionStore
import io.linearmc.region.Regions
import io.linearmc.region.files
import io.linearmc.region.open
import io.linearmc.region.payload
import io.linearmc.region.resetGlobals
import io.linearmc.region.same
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

@Timeout(180)
class CommandTest {
	@TempDir
	lateinit var root: Path

	private var worlds = 0
	private lateinit var world: Path
	private lateinit var command: LinearCommand

	private class User(vararg val nodes: String = arrayOf(HelpText.BASE)) : CommandUser {
		val lines = LinkedBlockingQueue<String>()

		override fun send(line: String) {
			lines.add(line)
		}

		override fun can(permission: String) = permission in nodes

		fun next(): String = lines.poll(60, TimeUnit.SECONDS) ?: error("no more lines")

		// Lines up to the one that contains text.
		fun until(text: String): List<String> = arrayListOf(next()).also { while (text !in it.last()) it.add(next()) }
	}

	@BeforeEach
	fun prepare() {
		Regions.setAnvil(::AnvilFile)
		next()
	}

	@AfterEach
	fun restore() {
		System.clearProperty("linearmc.compression-level")
		resetGlobals()
	}

	private fun next() {
		world = root.resolve("world${worlds++}")
		for (name in listOf("region", "entities", "poi")) Files.createDirectories(world.resolve(name))
		command = LinearCommand(object : CommandHost {
			override fun worlds() = listOf("world_nether", "world", "other")

			override fun folders(world: String) = if (world == "world") listOf("region", "entities", "poi", "missing").map(this@CommandTest.world::resolve) else null
		})
	}

	private fun run(line: String, user: User = User()): User = user.also { command.run(it, line.split(' ').filter(String::isNotEmpty).toTypedArray()) }

	private fun reply(line: String, user: User = User()) = run(line, user).lines.single()

	private fun convert(options: String): List<String> = run("convert world $options --execute").until("Every old file was checked and replaced")

	private fun golden(name: String, folder: String = "region"): Path = Files.copy(Golden.root.resolve("$name/r.-3.7.linear"), world.resolve("$folder/r.-3.7.linear"))

	private fun anvil(name: String, folder: String = "region"): Path {
		val path = world.resolve("$folder/$name.mca")
		AnvilFile(path, path.parent).use { it.write(ChunkKey.of(path, 1), ByteBuffer.wrap(payload(1))) }
		return path
	}

	@Test
	fun `every way to ask for linear writes V3 in all three folders`() {
		for (options in listOf("--to linear", "--to-linear", "", "--from linear --to LINEAR")) {
			next()
			golden("v1")
			golden("v2-g8", "poi")
			if ("--from" !in options) anvil("r.1.1", "entities")
			val lines = convert(options)
			val what = if (options.startsWith("--to ")) "Copy from auto to linear (level 6, grid 8)" else if ("--from" in options) "Copy from linear to linear (level 6, grid 8)" else "Old saves to new faster saves"
			assertTrue(Regex("Queued [0-9a-f]{8} for world: ${Regex.escape(what)}\\.").matches(lines[0]), lines[0])
			assertTrue(Regex("Convert [0-9a-f]{8} Finished 100% (\\d)/\\1 Tidying old files finished").matches(lines[1]), lines[1])
			for (path in files(world).keys) assertEquals(Layout.V3, LayoutReader.layout(world.resolve(path)), "$options: $path")
		}
	}

	@Test
	fun `a job that leaves files says so`() {
		golden("v1")
		anvil("r.1.1")
		Files.createFile(world.resolve("region/r.2.2.mca")) // no chunk is left in it
		assertEquals("NOT COMPLETE: 1 file(s) left. Convert again later.", run("convert world --from mca --to linear --execute").until("NOT COMPLETE").last())
		assertEquals(Layout.V1, LayoutReader.layout(world.resolve("region/r.-3.7.linear")))
		convert("")
		convert("") // nothing left to do
	}

	@Test
	fun `old targets are refused and name the new one`() {
		golden("v1")
		val before = files(world)
		for (option in listOf("--to v1", "--to v2", "--to V3", "--to blinear", "--to b_linear", "--to pumpkin", "--to-blinear", "--grid 8")) {
			val line = reply("convert world $option --execute")
			assertTrue("Use --to linear. Usage: /linear" in line, line)
		}
		assertEquals("No jobs yet.", reply("queue list"))
		same(before, files(world))
	}

	@Test
	fun `from takes the same eight values`() {
		fun parse(line: String) = CommandParser.parse(line.split(' ').toTypedArray()) as Action.Convert
		val values = mapOf("mca" to From.MCA, "v1" to From.V1, "v2" to From.V2, "v3" to From.V3, "blinear" to From.B_LINEAR, "pumpkin" to From.PUMPKIN, "linear" to From.LINEAR, "auto" to From.AUTO)
		for ((text, from) in values) for ((target, to) in mapOf("mca" to Format.ANVIL, "linear" to Format.LINEAR)) {
			parse("convert world --from $text --to $target").run { assertEquals(listOf(from, to, true, null, 1), listOf(this.from, this.to, dryRun, level, threads)) }
		}
		assertEquals(From.ANY, parse("convert world --to-mca").from)
		val errors = mapOf(
			"convert" to "convert needs a world",
			"convert world --from v1 --to-linear" to "explicit convert needs --to <format>",
			"convert world --from v9 --to mca" to "--from must be mca|v1|v2|v3|blinear|pumpkin|linear|auto, got 'v9'",
			"convert world --to" to "--to needs a value",
			"convert world --level 23" to "--level must be 1..22, got '23'",
			"convert world --threads 0" to "--threads must be >= 1, got '0'",
			"convert world --fast" to "unknown convert flag '--fast'",
			"queue pause" to "queue pause needs a job id",
			"queue list x" to "queue list takes no job id",
			"queue stop" to "unknown queue op 'stop'",
			"help me" to "too many args for help",
			"chunks" to "unknown subcommand 'chunks'",
		)
		for ((line, error) in errors) assertEquals("$error. ${HelpText.USAGE}\n${HelpText.HELP}", reply(line))
	}

	// The property wins over the option, and the option over the world.
	@Test
	fun `without an option the level is the one of the world`() {
		val results = HashSet<List<Byte>>()
		for ((options, property, level) in listOf(Triple("", null, 1), Triple("--level 9", null, 9), Triple("--level 9", "12", 12), Triple("", "12", 12))) {
			next()
			Config.world(world, WorldValues(null, 1, null))
			if (property == null) System.clearProperty("linearmc.compression-level") else System.setProperty("linearmc.compression-level", property)
			val path = golden("v1")
			val expected = Files.copy(path, Files.createDirectories(root.resolve("expected$worlds")).resolve("r.-3.7.linear"))
			LinearRegion(expected, level).rewrite()
			val lines = convert(options)
			assertEquals(options != "" && property != null, lines[0] == "[region-format] sysprop linearmc.compression-level=12 overrides file 9 -> effective 12 (global)")
			assertArrayEquals(Files.readAllBytes(expected), Files.readAllBytes(path), "$options, property $property")
			results.add(Files.readAllBytes(path).asList())
		}
		assertEquals(3, results.size, "the levels can be told apart")
	}

	@Test
	fun `without execute it only lists the files`() {
		golden("v1")
		repeat(22) { anvil("r.$it.0", "poi") }
		val before = files(world)
		val lines = run("convert world").until("more.")
		assertTrue(lines[0].endsWith("for world: Old saves to new faster saves. Practice run, nothing changed."), lines[0])
		assertEquals("Dry-run plan for 'world': 23 candidate file(s) toward .linear (region=1, entities=0, poi=22); nothing converted.", lines[1])
		assertEquals(listOf("  region/r.-3.7.linear", "  poi/r.0.0.mca"), lines.subList(2, 4))
		assertEquals(23, lines.size)
		assertEquals("  ... and 3 more.", lines.last())
		assertEquals("Dry-run plan for 'world': 0 candidate file(s) from pumpkin toward .mca (region=0, entities=0, poi=0); nothing converted.", run("convert world --from pumpkin --to mca --dry-run").until("plan").last())
		same(before, files(world))
		assertEquals("Unknown world 'nowhere'.", reply("convert nowhere"))
	}

	// Every file goes back, also Pumpkin, and what the server creates meanwhile is .mca.
	@Test
	fun `back to mca takes the whole world and forces its format`() {
		golden("pumpkin-g2")
		golden("v3-g8", "poi")
		Config.world(world, WorldValues("LINEAR", null, null))
		val seen = LinkedBlockingQueue<Format>()
		Regions.setAnvil { path, folder -> seen.add(Config.format(world.resolve("region"))); AnvilFile(path, folder) }
		assertTrue("New saves back to old" in convert("--to-mca")[0])
		assertEquals(setOf(Format.ANVIL), seen.toSet())
		assertEquals(Format.LINEAR, Config.format(world.resolve("region")))
		assertEquals(setOf("region/r.-3.7.mca", "poi/r.-3.7.mca"), files(world).keys.filter { "legacy" !in it }.toSet())
	}

	@Test
	fun `a job can be paused, resumed and cancelled between files`() {
		repeat(5) { anvil("r.$it.0") }
		val turns = Semaphore(0)
		Regions.setAnvil { path, folder -> turns.acquire(); AnvilFile(path, folder) }
		val user = run("convert world --execute")
		val name = user.next().substringAfter("Queued ").take(8)
		assertEquals("conversion already running for ${world.resolve("region")}", reply("convert world --execute"))
		while ("Working 0% 0/5" !in reply("queue list")) Thread.sleep(5)
		while (!turns.hasQueuedThreads()) Thread.sleep(5) // a pause before the first file would hold that one too
		assertTrue(reply("queue pause $name").endsWith(" paused."))
		assertTrue(reply("queue pause $name").endsWith("from PAUSED"))
		turns.release(5)
		while ("Paused 20% 1/5" !in reply("queue list")) Thread.sleep(5)
		Thread.sleep(150)
		assertEquals(listOf("Old saves to new faster saves world", "Tidying old files r.0.0", "Try 1 of 3", "An old file goes only after its copy is checked"), run("queue status $name").lines.drop(1))
		turns.drainPermits()
		assertTrue(reply("queue resume ${name.uppercase()}").endsWith(" resumed."))
		assertTrue(reply("queue cancel $name").endsWith(" cancelled."))
		turns.release(5)
		assertTrue(" Cancelled " in user.until("Stopped by you. Start again if you want.").first())
		assertTrue(files(world).keys.any { it.endsWith(".mca") }, "it did not go on")
		assertEquals("Ambiguous id, use full id. See /linear queue list.", reply("queue status ${name.take(3)}"))
		assertEquals("No job zzzz. See /linear queue list.", reply("queue cancel zzzz"))
		assertEquals("Cleared 1 terminal convert job(s).", reply("queue clear"))
		assertEquals("No jobs yet.", reply("queue list"))
	}

	// A region that can never be saved.
	private class Stuck : RegionStore {
		@Volatile var dirty = true

		override fun flush() = if (dirty) throw IOException("test") else Unit

		override fun isDirty() = dirty

		override fun read(key: Long): DataInputStream? = null

		override fun write(key: Long, data: ByteBuffer) {}

		override fun has(key: Long) = false

		override fun close() {}
	}

	@Test
	fun `only unsaved regions of the same world stop a conversion`() {
		val other = Stuck().also { FolderFlush.of(root.resolve("elsewhere/region")).mark(it) }
		golden("v1")
		val region = open(world.resolve("poi/r.0.0.linear"))
		region.write(1, ByteBuffer.wrap(payload(1)))
		assertTrue("Finished 100%" in convert("")[1], "its own changes are saved first")
		region.close()
		val stuck = Stuck().also { FolderFlush.of(world.resolve("poi")).mark(it) }
		val mca = anvil("r.0.0")
		val lines = run("convert world --execute").until("Wait a bit")
		assertEquals("FAILED: quiesce gate: 1 folder(s) still dirty after flush; convert NOT started", lines[2])
		assertTrue(Files.exists(mca))
		other.dirty = false
		stuck.dirty = false
	}

	@Test
	fun `a failed file is named and stays`() {
		val path = Files.write(world.resolve("region/r.0.0.mca"), ByteArray(9000) { 1 })
		Files.write(world.resolve("region/r.0.0.linear"), ByteArray(9))
		val lines = run("convert world --execute").until("Try again")
		assertTrue(lines[2].startsWith("FAILED: $path: shadow pair: "), lines[2])
		assertEquals("A copy lost its shadow. Try again.", lines.last())
		assertEquals(2, files(world).size)
	}

	@Test
	fun `each part needs its own permission or the common one`() {
		val parts = mapOf("stats" to HelpText.STATS, "convert nowhere" to HelpText.CONVERT, "queue list" to HelpText.QUEUE)
		val names = mapOf("stats" to "linearstats", "convert nowhere" to "linear convert", "queue list" to "linear queue")
		for (node in listOf(HelpText.STATS, HelpText.CONVERT, HelpText.QUEUE, HelpText.BASE)) {
			val user = User(node)
			assertTrue(command.allows(user))
			for ((line, needed) in parts) {
				val answer = run(line, User(node)).next()
				assertEquals(node != needed && node != HelpText.BASE, answer == "You do not have permission to use ${names[line]}.", "$node: $line")
			}
			assertEquals(listOf(HelpText.HELP, HelpText.PUMPKIN), run("help", user).lines.toList())
			val panel = User(node).also { command.stats(it, null) }.next()
			assertEquals(node != HelpText.STATS, panel == "You do not have permission to use linearstats.", node)
		}
		assertEquals("You do not have permission to use linear.", reply("help", User("minecraft.command.help")))
		assertEquals(emptyList<String>(), command.complete(User("x"), arrayOf("")))
	}

	@Test
	fun `stats show every number with its color`() {
		val folders = mapOf(
			"/srv/world/region" to FolderSnapshot(60, 5, 1, 0, 0, 1000, 400, 900, 1500, 2500, 7, 3, 2),
			"/srv/world/dimensions/minecraft/the_nether/poi" to FolderSnapshot(0, 0, 0, 1, 2, 0, 0, 0, 0, -1, 0, 0, 0),
			"/srv/world/entities" to FolderSnapshot(300, 1, 2, 0, 0, 1000, 1000, 0, 600_000, 61_000, 0, 0, 0),
		)
		val expected = listOf(
			"§6Linear stats (3 folders)§r",
			"§9the_neth L6§7 poi§a d0/512§a f0§a p99 0us§7 na§9 never Wnever hit 0/0§c q1 c2§r",
			"§9world L6§7 ent§c d300/512§c f2§c p99 600.0ms§c 0%§9 1m 1s W2.5s hit 0/0§c§r",
			"§9world L6§7 reg§e d60/512§e f1§a p99 1.5ms§a 60%§9 2.5s W2.5s hit 7/10§c o2§r",
			"§6TOTALS §9files=6§c fail=3§a 30%§9 3 folders cache-hits=7 cache-misses=3 oversized=2 quarantined=1 conflicts=2§r",
		)
		assertEquals(expected, StatsView.lines(null, folders))
		assertEquals(listOf("§6Linear stats (1 folders) filter=nether§r", expected[1]), StatsView.lines("nether", folders).take(2))
		assertEquals(listOf("§7linearstats: no Linear folders tracked (no linear I/O yet).§r"), StatsView.lines("End", folders))
	}

	@Test
	fun `completion knows commands, worlds, options and jobs`() {
		fun complete(line: String) = command.complete(User(), line.split(' ').toTypedArray())
		assertEquals(listOf("stats", "convert", "queue", "help", "-h", "--help", "?"), complete(""))
		assertEquals(listOf("convert"), complete("C"))
		for (start in listOf("convert", "stats")) assertEquals(listOf("world", "world_nether"), complete("$start Wo"))
		assertEquals(listOf("--to-linear", "--to-mca", "--to"), complete("convert world --t").filter { it != "--threads" })
		assertEquals(listOf("mca", "linear"), complete("convert world --to "))
		assertEquals(listOf("blinear", "b_linear"), complete("convert world --from b"))
		assertEquals(listOf("2", "20", "21", "22"), complete("convert world --level 2"))
		assertEquals(listOf("pause"), complete("queue p"))
		val id = run("convert world").next().substringAfter("Queued ").take(8)
		assertEquals(id, complete("queue status ").single().take(8))
		assertEquals(emptyList<String>(), complete("queue clear "))
		assertNull(command.complete(User(), arrayOf("help", "")).firstOrNull())
		assertThrows(UsageError::class.java) { CommandParser.parse(arrayOf("stats", " ")) }
	}
}
