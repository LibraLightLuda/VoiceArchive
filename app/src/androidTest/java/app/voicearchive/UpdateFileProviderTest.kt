package app.voicearchive

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class UpdateFileProviderTest {
    @Test fun updateFileHasReadableContentUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.resources.getBoolean(R.bool.github_updates))
        val directory = File(context.cacheDir, "updates")
        directory.mkdirs()
        val file = File.createTempFile("provider-test-", ".apk", directory)
        try {
            file.writeText("update")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            assertEquals("content", uri.scheme)
            assertEquals("update", context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() })
        } finally {
            file.delete()
        }
    }
}
