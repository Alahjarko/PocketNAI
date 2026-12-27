package net.pocketnai.domain.agent

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.data.mcp.McpBookGrant
import net.pocketnai.data.mcp.McpBookSelection
import net.pocketnai.data.mcp.McpShelf
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.openai.OpenAiImageParams
import org.junit.Test

class AgentUnifiedCoreTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun rejected(block: () -> Unit) {
        assertThat(runCatching(block).exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
    }

    @Test fun threeIndependentLayersAndLegacyDefaults() {
        for (permission in ChatToolPermission.entries) {
            for (n in listOf(1, 2, 12)) {
                assertThat(permission.allowsAuto(n, false)).isEqualTo(permission == ChatToolPermission.FULL ||
                    (permission == ChatToolPermission.SINGLE_IMAGE && n == 1))
                assertThat(permission.allowsAuto(n, true)).isEqualTo(permission == ChatToolPermission.FULL)
                assertThat(permission.allowsAuto(n, false, true)).isFalse()
            }
        }
        val old = Json.decodeFromString<LlmConfig>("""{"autoGenerate":true}""")
        assertThat(old.effectiveToolPermission).isEqualTo(ChatToolPermission.SINGLE_IMAGE)
        assertThat(old.visionReviewEnabled).isTrue()
        assertThat(old.comicAccess).isEmpty()
        val grants = mapOf("r" to ComicAccessLevel.READ, "e" to ComicAccessLevel.EDIT)
        val cfg = old.copy(comicAccess = grants, visionReviewEnabled = false)
        assertThat(Json.decodeFromString<LlmConfig>(Json.encodeToString(cfg))).isEqualTo(cfg)
        val policy = AgentPermissionsSnapshot(ChatToolPermission.FULL, grants, false)
        rejected { policy.checkVision() }
        rejected { policy.checkWrite("r") }
        policy.checkWrite("e")
        assertThat(ComicAccessLevel.entries.map { it.label }).containsExactly("不共享", "只读", "可编辑").inOrder()
        assertThat(ComicAccessLevel.entries.filter { it.canRead }).containsExactly(ComicAccessLevel.READ, ComicAccessLevel.EDIT)
        assertThat(ComicAccessLevel.entries.single { it.canEdit }).isEqualTo(ComicAccessLevel.EDIT)
    }

    @Test fun legacyGrantsAndDraftSelectionStayGranular() {
        val selection = Json.decodeFromString<McpBookSelection>(
            """{"grants":{"a":{"lettering":true},"b":{},"c":{"level":"READ","append":true}},"current":"a"}""")
        val shelf = McpShelf(previous = selection)
        assertThat(shelf.configuredCount).isEqualTo(3)
        assertThat(shelf.effectiveCurrent).isEqualTo("a")
        assertThat(shelf.accessOf("a")).isEqualTo(ComicAccessLevel.EDIT)
        assertThat(shelf.accessOf("b")).isEqualTo(ComicAccessLevel.READ)
        assertThat(shelf.accessOf("c")).isEqualTo(ComicAccessLevel.READ)
        assertThat(shelf.accessOf("d")).isEqualTo(ComicAccessLevel.NONE)
        val old = selection.grants.getValue("a")
        assertThat(old.level).isNull()
        assertThat(old.lettering && !old.append && !old.arrange && !old.pageChanges).isTrue()
        assertThat(McpBookGrant.fromLevel(ComicAccessLevel.NONE)).isNull()
        assertThat(McpBookGrant.fromLevel(ComicAccessLevel.READ)).isEqualTo(McpBookGrant.readOnly())
        val editable = McpBookGrant.editable()
        assertThat(editable.append && editable.lettering && editable.arrange && editable.pageChanges).isTrue()
        assertThat(Json.decodeFromString<McpBookSelection>(Json.encodeToString(selection))).isEqualTo(selection)
    }

    @Test fun exactTransportVocabularyAndMinimalLetters() {
        val tools = McpProtocol.schema.map { it.jsonObject }
        val names = tools.map { it.getValue("name").jsonPrimitive.content }
        assertThat(names).containsExactly("get_capabilities", "generate_image", "inpaint_image", "inspect_image",
            "get_image_task", "get_image_result", "cancel_image_task", "list_comics", "read_comic",
            "create_or_append_comic", "generate_comic_pages", "mutate_comic", "letter_comic_page")
        fun schema(name: String) = tools.single { it.string("name") == name }.getValue("inputSchema").jsonObject
        fun JsonObject.required() = getValue("required").jsonArray.map { it.jsonPrimitive.content }
        val generate = schema(AgentTools.GENERATE_COMIC_PAGES)
        assertThat(generate.required()).containsExactly("request_id", "pages")
        assertThat(generate.getValue("properties").jsonObject.keys).containsNoneOf("action", "replacements", "book_revision")
        val letter = schema(AgentTools.LETTER_COMIC_PAGE)
        assertThat(letter.required()).containsExactly("book_id", "page", "revision")
        val item = letter.getValue("properties").jsonObject.getValue("letters").jsonObject.getValue("items").jsonObject
        assertThat(item.required()).containsExactly("text", "x", "y").inOrder()
        val layer = Json.decodeFromString<Layer>("""{"text":"云","x":0.4,"y":0.2}""").applyTo(null)
        assertThat(layer.kind).isEqualTo(LetterKind.Speech)
        assertThat(layer.size).isEqualTo(.036f)
        assertThat(layer.vertical).isFalse()
        assertThat(layer.rotationDeg).isEqualTo(0f)
        val actions = schema(AgentTools.MUTATE_COMIC).getValue("properties").jsonObject
            .getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertThat(actions).containsExactly("replace_art", "switch_mode", "delete_page", "move", "insert", "merge", "undo")
        val chat = listOf(ImageChatTools.schema[0], ImageChatTools.schema[1], ReviewTools.image, ReviewTools.inpaint,
            ComicProjectTools.list, ComicTools.read, ComicTools.assemble, ComicTools.generate(ComicMode.Page),
            ComicProjectTools.mutate, ComicTools.letter)
        val chatNames = chat.map { it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
        assertThat(chatNames).containsExactlyElementsIn(names - setOf("get_image_task", "get_image_result", "cancel_image_task"))
    }

    @Test fun imageEnvelopesAndReadScopesAreUnambiguous() {
        fun rows(raw: String) = AgentTools.imageRows(obj(raw))
        assertThat(rows("""{"prompt":"sky"}""")).hasSize(1)
        assertThat(rows("""{"images":[{"prompt":"sky"},{"prompt":"sun"}]}""")).hasSize(2)
        rejected { rows("{}") }
        rejected { rows("""{"prompt":null}""") }
        rejected { rows("""{"images":[{"prompt":"sky"},{"prompt":" "}]}""") }
        rejected { rows("""{"prompt":"sky","images":[]}""") }
        rejected { rows("""{"images":[{"prompt":"sky"}]}""") }
        rejected { rows("""{"images":${List(13) { """{"prompt":"sky"}""" }}}""") }
        val inherited = rows("""{"prompt":"","negative_prompt":"lowres","width":832,"height":1216,"seed":null,"images":[{"prompt":"sky"},{"prompt":"sun","width":1024}]}""")
        assertThat(inherited).hasSize(2)
        assertThat(inherited[0].string("negative_prompt")).isEqualTo("lowres")
        assertThat(inherited[0]["width"]!!.jsonPrimitive.int).isEqualTo(832)
        assertThat(inherited[0].containsKey("seed")).isFalse()
        assertThat(inherited[1]["width"]!!.jsonPrimitive.int).isEqualTo(1024)
        assertThat(inherited[1]["height"]!!.jsonPrimitive.int).isEqualTo(1216)
        assertThat(rows("""{"prompt":null,"images":[{"prompt":"a"},{"prompt":"b"}]}""")).hasSize(2)
        rejected { rows("""{"unknown_key":1,"images":[{"prompt":"a"},{"prompt":"b"}]}""") }
        rejected { rows("""{"prompt":"conflict","images":[{"prompt":"a"},{"prompt":"b"}]}""") }
        val geminiReq = GeminiProtocol.request(
            LlmConfig(model = "gemini-4-helium", dialect = LlmDialect.GEMINI),
            listOf(wireMessage("user", "画两页漫画")),
            buildJsonArray {
                ImageChatTools.schema.forEach(::add)
                add(ComicTools.generate(ComicMode.Page))
            },
        )
        val decls = geminiReq.getValue("tools").jsonArray.single().jsonObject
            .getValue("functionDeclarations").jsonArray.associateBy { it.jsonObject.string("name") }
        val imagesDesc = decls.getValue("generate_image").jsonObject
            .getValue("parameters").jsonObject.getValue("properties").jsonObject
            .getValue("images").jsonObject.string("description")
        val pagesDesc = decls.getValue("generate_comic_pages").jsonObject
            .getValue("parameters").jsonObject.getValue("properties").jsonObject
            .getValue("pages").jsonObject.string("description")
        assertThat(imagesDesc).isNotEmpty()
        assertThat(pagesDesc).isNotEmpty()
        assertThat(ComicRead.parse(obj("{}")).page).isNull()
        assertThat(ComicRead.parse(obj("""{"scope":"outline","first_page":3}""")).firstPage).isEqualTo(3)
        val crop = """{"left":0.1,"top":0.2,"right":0.8,"bottom":0.9}"""
        val page = ComicRead.parse(obj("""{"book_id":"a","page":2,"region":$crop}"""))
        assertThat(page.page).isEqualTo(2)
        assertThat(page.region).isEqualTo(Area(.1f, .2f, .8f, .9f))
        rejected { ComicRead.parse(obj("""{"region":$crop}""")) }
        rejected { ComicRead.parse(obj("""{"scope":"outline","page":1}""")) }
        rejected { ComicRead.parse(obj("""{"scope":"page","page":0}""")) }
    }

    @Test fun zeroCostAssemblyAndBothGenerationProviders() {
        fun assemble(raw: String) = McpComics.parse(AgentTools.CREATE_OR_APPEND_COMIC, obj(raw), null)
        assertThat(assemble("""{"title":"空"}""").blank).isTrue()
        val assembled = assemble("""{"reading_direction":"rtl","pages":[{"ref_ids":["ref_1"]}]}""")
        assertThat(assembled.draft.readingDirection).isEqualTo(ReadingDirection.RTL)
        assertThat(assembled.prompts).isEmpty()
        val panels = assemble("""{"mode":"panels","pages":[{"ref_ids":["a","b"]}]}""")
        assertThat(panels.page(0, panels.refs.single()).paths).containsExactly("a", "b").inOrder()
        assertThat(assembled.page(0, listOf("art")).fullArt).isEqualTo("art")
        val continued = McpComics.parse(AgentTools.CREATE_OR_APPEND_COMIC,
            obj("""{"book_id":"${assembled.draft.id}","pages":[{"ref_ids":["ref_2"]}]}"""), assembled.draft)
        assertThat(continued.draft.id).isEqualTo(assembled.draft.id)
        assertThat(continued.draft.pages.single().rightToLeft).isTrue()
        fun generate(raw: String) = McpComics.parse(AgentTools.GENERATE_COMIC_PAGES, obj(raw), null)
        val nai = generate("""{"pages":[{"scenes":["sky"]}]}""")
        assertThat(nai.prompts.single().string("provider")).isEqualTo("novelai")
        val open = generate("""{"provider":"openai","pages":[{"scenes":["sky"],"size":"1024x1024","quality":"medium"}]}""")
        val row = open.prompts.single()
        assertThat(row.string("provider")).isEqualTo("openai")
        val parsed = ImageChatTools.parseOpenAi(ToolCall("x", AgentTools.GENERATE_IMAGE,
            JsonObject(row - "provider").toString()), OpenAiImageParams())
        assertThat(parsed.quality).isEqualTo("medium")
        assertThat(parsed.prompt).contains("sky")
        for (action in listOf("replace", "undo")) rejected {
            generate("""{"action":"$action","pages":[{"scenes":["sky"]}]}""")
        }
        rejected { generate("""{"provider":"unknown","pages":[{"scenes":["sky"]}]}""") }
    }

    @Test fun pageAndBookMutationsAreAtomicAndRevisionBound() {
        val page = ComicPage(fullArt = "original", pictures = listOf("a", "b", "", ""), layout = Layout.Pair,
            letters = listOf(Letter("云")))
        val book = ComicBook("A", "a", pages = listOf(page, ComicPage(fullArt = "other")))
        val source = ComicBook("B", "b", pages = listOf(ComicPage(fullArt = "source")))
        fun input(fields: String) = obj("""{"book_id":"a","book_revision":"${book.orderRevision()}",$fields}""")
        fun single(fields: String) = ComicMutation.parse(input(""""page":1,$fields"""), book)
        val switched = checkNotNull(single(""""action":"switch_mode","mode":"multi_panel"""").resolve(emptyMap()))
        assertThat(switched.pageMode).isEqualTo(PageMode.MULTI_PANEL)
        assertThat(switched.switchPageMode(PageMode.WHOLE_PAGE)).isEqualTo(page)
        val changed = single(""""action":"replace_art","revision":"p","ref_id":"r"""").resolve(mapOf("r" to "new"))
        assertThat(changed).isEqualTo(page.copy(fullArt = "new"))
        rejected { single(""""action":"replace_art","ref_id":"r"""") }
        val rebuilt = single(""""action":"replace_art","revision":"p","replacement":{"ref_ids":["a"]}""")
        assertThat(rebuilt.resolve(mapOf("a" to "art"))?.fullArt).isEqualTo("art")
        val copy = single(""""action":"replace_art","revision":"p","source":{"book_id":"b","page":1,"revision":"q"}""")
        val copied = checkNotNull(copy.resolve(emptyMap(), source.pages.single()))
        assertThat(copied.id).isEqualTo(page.id)
        assertThat(copied.sourceBookId).isEqualTo(source.id)
        assertThat(copied.fullArt).isEqualTo("source")
        val delete = single(""""action":"delete_page"""")
        assertThat(book.changePage(delete.number, delete.resolve(emptyMap())).pages).hasSize(1)
        val bulk = ArtworkRequest.parse(input(""""action":"replace_art","replacements":[{"page":1,"ref_id":"r"}]"""))
        val swapped = book.swapArtwork(bulk, mapOf("r" to "new"))
        assertThat(swapped.pages.first()).isEqualTo(changed)
        assertThat(book.pages.first()).isEqualTo(page)
        fun arrange(fields: String) = ComicProjectTools.plan(input(fields), listOf(book, source), book, emptySet()).updated
        assertThat(arrange(""""action":"move","first_page":1,"to_page":2""").pages.first()).isEqualTo(book.pages.last())
        val from = """"source_book_id":"b","source_revision":"${source.orderRevision()}""""
        val inserted = arrange(""""action":"insert","first_page":1,"to_page":1,$from""")
        assertThat(inserted.pages.first().fullArt).isEqualTo("source")
        val merged = arrange(""""action":"merge",$from""")
        val restored = ComicProjectTools.plan(obj("""{"action":"undo"}"""), listOf(merged, source), merged, emptySet())
        assertThat(restored.updated).isEqualTo(book)
        rejected { arrange(""""action":"merge","source_book_id":"b","source_revision":"stale"""") }
    }
}
