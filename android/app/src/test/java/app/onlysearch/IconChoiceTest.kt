package app.onlysearch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IconChoiceTest {
    @Test fun readsEveryKind() {
        assertEquals(IconChoice.Own, parseIcon("app"))
        assertEquals(IconChoice.Pack("com.example.icons", "ic_mail_2"), parseIcon("pack:com.example.icons/ic_mail_2"))
        assertArrayEquals(byteArrayOf(1, 2, 3), (parseIcon("img:AQID") as IconChoice.Image).png)
    }

    @Test fun anythingElseIsTheDefault() {
        listOf(null, "", "App", "app ", "pack:", "pack:com.example", "pack:/ic", "pack:com.example/", "pack:a/b/c", "pack:a/other:drawable/b",
            "img:", "img:not base64!", "img:AQI*", "https://example.com/i.png").forEach { assertNull("$it", parseIcon(it)) }
    }
}
