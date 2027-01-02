package io.legado.app.help.ai

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.ui.book.info.BookAiAssistantLauncher
import io.legado.app.ui.config.builtinDefaultModelSummary
import io.legado.app.ui.config.builtinFeatureModelSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AiBuiltinTextEligibilityTest {
    @Test
    fun compactStoryboardUsesTheSameReasoningOffRequirementForListAndSavedSelection() {
        ApplicationProvider.getApplicationContext<Application>().injectAsAppCtx()
        val canTurnOff = AiModel("gpt-5.4")
        val cannotTurnOff = AiModel("gpt-6.2-sol")
        val provider = AiDefaultProviders.all().single { it.id == "openai" }
            .copy(apiKey = "fixture")
            .withFetchedModels(listOf(canTurnOff, cannotTurnOff))
        val readAloud = AiBuiltinFeature.READ_ALOUD
        assertEquals(listOf(canTurnOff.id), provider.builtinTextCandidates(readAloud, requireReasoningOff = true).map { it.id })
        val selection = AiModelSelection(provider.id, cannotTurnOff.id)
        assertEquals(
            AiTextModelResolution.Unavailable(R.string.ai_read_aloud_requires_reasoning_off),
            resolveBuiltinTextModel(readAloud, selection, listOf(provider), requireReasoningOff = true),
        )
        assertEquals(
            selection,
            resolveBuiltinTextModel(readAloud, selection, listOf(provider), requireReasoningOff = false).requireModel().selection,
        )
    }

    @Test
    fun missingAndRestoredKeyInChapterPurificationAndCharacterCards() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>().also { it.injectAsAppCtx() }
        val requests = LinkedBlockingQueue<Triple<String, String?, Boolean>>()
        val server = StubChatServer(requests)
        try {
            verifyBuiltinTextRecovery(context, "http://127.0.0.1:${server.port}/v1")
            val chapter = Triple("manual-text", "Bearer fixture-key", false)
            val card = Triple("catalog-tools", "Bearer fixture-key", true)
            // 每次检查都包含章节初审、复核和角色卡生成。
            assertEquals(listOf(chapter, chapter, card, chapter, chapter, card), requests.toList())
        } finally {
            server.close()
        }
    }
}

/**
 * 监听 127.0.0.1 的最小 OpenAI 兼容服务。
 * 本地单测跑在 Android 单元测试类路径上，取不到 com.sun.net.httpserver，所以用 ServerSocket 自建桩。
 */
private class StubChatServer(
    private val requests: LinkedBlockingQueue<Triple<String, String?, Boolean>>,
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))

    val port: Int
        get() = serverSocket.localPort

    private val worker = thread(name = "stub-chat-server", isDaemon = true) {
        while (!serverSocket.isClosed) {
            try {
                serverSocket.accept().use { handle(it) }
            } catch (_: Exception) {
                return@thread
            }
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
        worker.join(2_000)
    }

    private fun handle(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        if (!requestLine.startsWith("POST ")) {
            respond(socket.getOutputStream(), "{}")
            return
        }
        var contentLength = 0
        var authorization: String? = null
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            when (name) {
                "content-length" -> contentLength = value.toIntOrNull() ?: 0
                "authorization" -> authorization = value
            }
        }
        val buffer = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val count = input.read(buffer, read, contentLength - read)
            if (count <= 0) break
            read += count
        }
        val body = JsonParser.parseString(String(buffer, 0, read, Charsets.UTF_8)).asJsonObject
        val id = body.get("model").asString
        val hasTools = (body.getAsJsonArray("tools")?.size() ?: 0) > 0
        requests.add(Triple(id, authorization, hasTools))
        val content = if (id == "manual-text" && body.isPurifyReviewRequest()) {
            """{"additional":[]}"""
        } else if (id == "manual-text") {
            """{"rules":[{"type":"ad","id":2,"old":"本书由某小说群整理，请下载后删除。","new":""}]}"""
        } else {
            "| 姓名 | 人物介绍 |\n| --- | --- |\n| 阿雪 | 阿雪住在山脚。 |"
        }
        val message = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", content)
        }
        val choice = JsonObject().apply {
            add("message", message)
            addProperty("finish_reason", "stop")
        }
        val payload = JsonObject().apply {
            addProperty("model", id)
            add("choices", JsonArray().apply { add(choice) })
        }.toString()
        respond(socket.getOutputStream(), payload)
    }

    private fun respond(output: OutputStream, payload: String) {
        val bytes = payload.toByteArray()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray()
        output.write(header)
        output.write(bytes)
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (builder.isEmpty()) null else builder.toString()
            if (value == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(value.toChar())
            if (builder.length > 8_192) return builder.toString()
        }
    }
}

internal suspend fun verifyBuiltinTextRecovery(context: Context, endpoint: String) {
    val provider = AiProviderSetting(
        id = "builtin-text-fixture", name = "Fixture", type = AiProviderType.OPENAI,
        builtIn = false, apiKey = "fixture-key", baseUrl = endpoint,
    )
    val toolModel = AiModel("catalog-tools", displayName = "Card model", modelInfo = AiModelInfo(
        provider.modelConfigurationKey(), inputModalities = AiModelValue(listOf("text")),
        outputModalities = AiModelValue(listOf("text")), toolCalling = AiModelValue(true),
    ))
    val saved = AiProviderStore.saveProvider(provider.withFetchedModels(listOf(toolModel)).withManualModel("manual-text", AiModelType.CHAT))
    val plain = AiModelSelection(saved.id, "manual-text")
    val tools = AiModelSelection(saved.id, toolModel.id)
    val purify = AiBuiltinFeature.PURIFY
    val character = AiBuiltinFeature.CHARACTER_CARD
    check(saved.builtinTextCandidates(purify).map { it.id }.toSet() == setOf(plain.modelId, tools.modelId))
    check(saved.builtinTextCandidates(character).map { it.id } == listOf(tools.modelId))
    check(saved.builtinTextCandidates(null).map { it.id } == listOf(tools.modelId))
    check(saveBuiltinTextModel(null, tools) is AiTextModelResolution.Available)
    check(saveBuiltinTextModel(purify, plain) is AiTextModelResolution.Available)
    check(saveBuiltinTextModel(character, null) is AiTextModelResolution.Available)
    val needsTools = AiTextModelResolution.Unavailable(R.string.ai_builtin_tools_required)
    check(saveBuiltinTextModel(null, plain) == needsTools && aiBuiltinModels.defaultSelection() == tools)
    check(saveBuiltinTextModel(character, plain) == needsTools && aiBuiltinModels.overrideSelection(character) == null)

    AiConfig.internalMcpEnabled = true
    AiConfig.purifyChapterRetryCount = 0
    val chapter = listOf("第一章", "本书由某小说群整理，请下载后删除。")
    val entry = BookAiAssistantLauncher.characterCardSelection(Book(bookUrl = "fixture:book", name = "测试书"), "阿雪", 0, "第一章")
    val cardSession = AiCharacterCardSession(entry, tools, "auto")
    suspend fun generateChapter() = AiPurifyHelper.generateRuleCandidates(chapter, "第一章")
    suspend fun verifyGeneration() {
        check(generateChapter().rules.single().old == chapter.last())
        check(cardSession.generate {}.form?.name == "阿雪")
    }
    fun setKey(key: String) {
        val current = requireNotNull(AiProviderStore.provider(provider.id))
        AiProviderStore.saveProvider(current.copy(apiKey = key))
    }
    verifyGeneration()
    setKey("")
    val providers = AiProviderStore.providers()
    val missing = context.getString(R.string.ai_builtin_key_missing)
    val reason = AiTextModelResolution.Unavailable(R.string.ai_builtin_key_missing)
    val locked = providers.single { it.id == provider.id }
    check(locked.builtinTextCandidates(purify).isEmpty() && locked.builtinTextCandidates(character).isEmpty())
    check(locked.modelProviderIssue() == R.string.ai_builtin_key_missing)
    check(saveBuiltinTextModel(purify, tools) == reason && saveBuiltinTextModel(character, tools) == reason)
    check(aiBuiltinModels.selection(purify) == plain && aiBuiltinModels.selection(character) == tools)
    check(context.builtinFeatureModelSummary(purify, providers).let { plain.modelId in it && missing in it })
    check(context.builtinFeatureModelSummary(character, providers).let { "Card model" in it && missing in it })
    check(context.builtinDefaultModelSummary(providers).startsWith(missing))
    check(runCatching { generateChapter() }.exceptionOrNull()?.message == missing)
    check(runCatching { cardSession.generate {} }.exceptionOrNull()?.message == missing)

    setKey("fixture") // partial input while the provider form autosaves
    check(character.selectedTextModel() == AiTextModelResolution.Unavailable(R.string.ai_model_catalog_refresh_required))
    setKey("fixture-key")
    check(aiBuiltinModels.overrideSelection(purify) == plain && aiBuiltinModels.overrideSelection(character) == null)
    check(aiBuiltinModels.defaultSelection() == tools)
    check(missing !in context.builtinFeatureModelSummary(purify, AiProviderStore.providers()))
    check(context.builtinFeatureModelSummary(character, AiProviderStore.providers()) == context.getString(R.string.ai_builtin_follow_default))
    verifyGeneration()
}
