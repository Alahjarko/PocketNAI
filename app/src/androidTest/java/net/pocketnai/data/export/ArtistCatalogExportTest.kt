package net.pocketnai.data.export

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import net.pocketnai.data.artistlab.ArtistCatalogReader
import net.pocketnai.domain.artistlab.ArtistCatalogEntry
import net.pocketnai.domain.artistlab.ArtistCatalogImport
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class ArtistCatalogExportTest {
    @Test fun bundledPreviewsDecodeAndCatalogRoundTrips() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog = context.assets.open("artist-lab/previews.json").bufferedReader().use { it.readText() }
        val artists = Json.decodeFromString<List<ArtistCatalogEntry>>(catalog)
        val previews = artists.flatMap { it.previews }
        val file = File.createTempFile("catalog", ".zip", context.cacheDir)
        val uri = Uri.fromFile(file)
        try {
            ArtistCatalogExporter(context).export(uri, ArtistCatalogExportFormat.ZIP, artists, setOf(artists.first().tag))
            val result = ArtistCatalogReader(context).read(uri)
            assertThat(result.artists.map { it.tag }).isEqualTo(artists.map { it.tag })
            assertThat(result.excluded).containsExactly(artists.first().tag)
            ZipFile(file).use { zip ->
                val config = zip.getInputStream(zip.getEntry("artist-catalog.json")).bufferedReader().use { it.readText() }
                assertThat(ArtistCatalogImport.parse(config.replace(".webp", ".jpg"))).isEqualTo(result)
                assertThat(previews).isNotEmpty()
                for (preview in previews) {
                    val entry = checkNotNull(zip.getEntry("previews/${preview.asset}"))
                    zip.getInputStream(entry).use {
                        checkNotNull(BitmapFactory.decodeStream(it)) { preview.asset }.recycle()
                    }
                }
            }
        } finally {
            file.delete()
        }
    }
}
