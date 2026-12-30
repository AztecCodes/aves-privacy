package deckers.thibault.aves.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MimeTypesTest {
    // on mismatch, the Media Store appends its own extension when renaming, e.g. `.heif.heic`
    @Test
    fun `HEIC and HEIF extensions match the Media Store types`() {
        assertEquals(".heic", MimeTypes.extensionFor(MimeTypes.HEIC, null))
        assertEquals(".heics", MimeTypes.extensionFor(MimeTypes.HEIC_SEQUENCE, null))
        assertEquals(".heif", MimeTypes.extensionFor(MimeTypes.HEIF, null))
    }
}
