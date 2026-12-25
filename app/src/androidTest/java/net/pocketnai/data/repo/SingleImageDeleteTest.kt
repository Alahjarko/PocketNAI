package net.pocketnai.data.repo

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.pocketnai.data.files.GenerationFileStore
import net.pocketnai.data.local.GeneratedImageEntity
import net.pocketnai.data.local.Mappers
import net.pocketnai.data.local.PocketNaiDatabase
import net.pocketnai.domain.image.LiveReferencePathsProvider
import net.pocketnai.domain.model.GalleryFilter
import net.pocketnai.domain.model.Generation
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.GenerationStatus
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.model.ModelCatalog
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SingleImageDeleteTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(base.cacheDir, "single-image-${UUID.randomUUID()}")
    private val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
    }
    private val database = Room.inMemoryDatabaseBuilder(context, PocketNaiDatabase::class.java).build()
    private val dao = database.generationDao()
    private val files = GenerationFileStore(context)
    private val repository = GenerationRepository(
        api = unused(), credentialStore = unused(), dao = dao, fileStore = files,
        liveReferencePaths = LiveReferencePathsProvider { emptySet() }, clock = { 123L },
    )

    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected offline fixture call: ${method.name}") } as T

    @After fun close() {
        database.close()
        root.deleteRecursively()
    }

    private val png by lazy {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        out.toByteArray()
    }

    private suspend fun insertBatch(
        id: String = "batch", count: Int = 4, status: GenerationStatus = GenerationStatus.SUCCEEDED,
    ) {
        val profile = ModelCatalog.profileOf(ImageModel.V4_5_FULL)
        val params = GenerationParams.defaultsFor(profile).copy(prompt = "sky", sampleCount = count.coerceAtLeast(1))
        dao.upsertGeneration(Mappers.toEntity(Generation(id, 1L, 1L, status, "sky", "sky", params, profile.paramsVersion)))
        val reference = files.writeReference("shared", png)
        dao.insertReferences(listOf(Mappers.toEntity(ReferenceImage(
            id = "ref", role = ReferenceRole.IMG2IMG, ordinal = 0, relativePath = files.referenceRelativePath("shared"),
            width = 2, height = 2, byteSize = reference.length(), sha256 = "shared", createdAt = 1,
        ), id)))
        files.generationDir(id).mkdirs()
        dao.upsertImages((1..count).map { ordinal ->
            val path = files.relativePathOf(id, ordinal)
            files.resolve(path).writeBytes(png)
            GeneratedImageEntity("$id-$ordinal", id, ordinal, null, path, 2, 2, png.size.toLong(),
                "fixture-$ordinal", null, 1L, null)
        })
    }

    @Test fun softDeleteUndoAndPurgePreserveSiblingsUntilLastImage() = runBlocking<Unit> {
        insertBatch()
        val path = files.relativePathOf("batch", 2)
        val siblings = listOf("batch-1", "batch-3", "batch-4")
        repository.markImageDeleted("batch-2")
        assertThat(repository.observeGallery().first().map { it.imageId }).containsExactlyElementsIn(siblings).inOrder()
        assertThat(repository.galleryOrder(GalleryFilter.None)).containsExactlyElementsIn(siblings).inOrder()
        assertThat(repository.loadDetail("batch-2")).isNull()
        assertThat(repository.loadDetail("batch-3")!!.liveSiblingCount).isEqualTo(3)
        assertThat(dao.observeGenerations().first().single().imageCount).isEqualTo(3)
        assertThat(dao.observeRecentGenerations(10).first().single().imageCount).isEqualTo(3)
        assertThat(dao.allUnfavoritedImages().map { it.id }).containsExactlyElementsIn(siblings)
        assertThat(dao.deleteScopedUnfavorited(listOf("batch-2"))).isEmpty()
        assertThat(dao.findImage("batch-2")!!.deletedAt).isEqualTo(123L)
        assertThat(dao.countAllImages("batch")).isEqualTo(4)
        assertThat(dao.galleryOriginOf(path)).isNull()
        assertThat(dao.observeGalleryOrigin("batch-2").first()).isNull()
        assertThat(files.exists(path)).isTrue()

        repository.setImagesDeleted(setOf("batch-2"), false)
        assertThat(repository.loadDetail("batch-2")!!.liveSiblingCount).isEqualTo(4)
        assertThat(repository.galleryOrder(GalleryFilter.None)).containsExactly("batch-1", "batch-2", "batch-3", "batch-4").inOrder()
        assertThat(dao.galleryOriginOf(path)).isEqualTo("batch-2")

        repository.markImageDeleted("batch-2")
        repository.purgeDeleted()
        assertThat(dao.findImage("batch-2")).isNull()
        assertThat(files.exists(path)).isFalse()
        assertThat(dao.findGeneration("batch")).isNotNull()
        assertThat(dao.findImages("batch").map { it.id }).containsExactlyElementsIn(siblings)
        for (ordinal in listOf(1, 3, 4)) {
            assertThat(files.resolve(files.relativePathOf("batch", ordinal)).readBytes()).isEqualTo(png)
        }
        assertThat(dao.findReferences("batch")).hasSize(1)
        assertThat(files.exists(files.referenceRelativePath("shared"))).isTrue()

        repository.setImagesDeleted(setOf("batch-1", "batch-3"), true)
        repository.purgeDeleted()
        assertThat(dao.findGeneration("batch")).isNotNull()
        repository.markImageDeleted("batch-4")
        repository.purgeDeleted()
        assertThat(dao.findGeneration("batch")).isNull()
        assertThat(dao.findReferences("batch")).isEmpty()
        assertThat(files.generationDir("batch").exists()).isFalse()
    }

    @Test fun immediateDeleteAndScopedPurgeRespectOtherUndoWindowsAndStartupFinishesThem() = runBlocking<Unit> {
        insertBatch(count = 3)
        repository.setImagesDeleted(setOf("batch-1", "batch-2"), true)
        repository.deleteImageImmediately("batch-3")
        assertThat(dao.findImage("batch-3")).isNull()
        assertThat(files.exists(files.relativePathOf("batch", 3))).isFalse()
        assertThat(dao.countLiveImages("batch")).isEqualTo(0)
        assertThat(dao.countAllImages("batch")).isEqualTo(2)
        repository.purgeDeleted(setOf("batch-1"))
        assertThat(dao.findImage("batch-1")).isNull()
        assertThat(files.exists(files.relativePathOf("batch", 2))).isTrue()
        repository.cleanupOnStartup()
        assertThat(dao.findGeneration("batch")).isNull()
        assertThat(files.generationDir("batch").exists()).isFalse()
    }

    @Test fun cancelOnlyQueuedAndKeepActiveParentEvenAfterItsLastImageIsPurged() = runBlocking<Unit> {
        insertBatch("queued", 0, GenerationStatus.QUEUED)
        insertBatch("active", 2, GenerationStatus.GENERATING)
        val queuedPreview = files.writePreview("queued", 1, png)
        val activePreview = files.writePreview("active", 1, png)
        assertThat(repository.cancelQueued("queued")).isTrue()
        assertThat(repository.cancelQueued("queued")).isFalse()
        assertThat(dao.findGeneration("queued")).isNull()
        assertThat(files.generationDir("queued").exists()).isFalse()
        assertThat(queuedPreview.exists()).isFalse()
        assertThat(repository.cancelQueued("active")).isFalse()
        assertThat(activePreview.exists()).isTrue()
        repository.markImageDeleted("active-1")
        assertThat(dao.observeRecentGenerations(1).first().single().savedOrdinals).isEqualTo("2")
        repository.deleteImageImmediately("active-2")
        repository.purgeDeleted()
        assertThat(dao.countAllImages("active")).isEqualTo(0)
        assertThat(dao.findGeneration("active")!!.status).isEqualTo("GENERATING")
        assertThat(files.generationDir("active").isDirectory).isTrue()
    }

    @Test fun singleFileDeletionRejectsTraversalDirectoriesAndReferenceFiles() = runBlocking<Unit> {
        insertBatch()
        files.deleteImageFile(files.referenceRelativePath("shared"))
        files.deleteImageFile("generations/../references/shared.png")
        files.deleteImageFile("generations/batch")
        assertThat(files.exists(files.referenceRelativePath("shared"))).isTrue()
        assertThat(files.exists(files.relativePathOf("batch", 1))).isTrue()
    }
}
