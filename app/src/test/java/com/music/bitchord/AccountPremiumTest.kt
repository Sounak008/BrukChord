package com.music.bitchord

import com.music.bitchord.data.innertube.InnertubeParser
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountPremiumTest {

    private fun accountMenu(itemsJson: String): String = """
        {
          "actions": [{
            "openPopupAction": {
              "popup": {
                "multiPageMenuRenderer": {
                  "header": {
                    "activeAccountHeaderRenderer": {
                      "accountName": { "runs": [{ "text": "Alex" }] },
                      "email": { "simpleText": "alex@example.com" },
                      "accountPhoto": { "thumbnails": [{ "url": "https://example.com/a.jpg" }] }
                    }
                  },
                  "sections": [{
                    "multiPageMenuSectionRenderer": {
                      "items": [ $itemsJson ]
                    }
                  }]
                }
              }
            }
          }]
        }
    """.trimIndent()

    @Test
    fun `free account with Get Music Premium upsell and Paid memberships is not premium`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "UNLIMITED" },
                    "title": { "runs": [{ "text": "Get Music Premium" }] },
                    "navigationEndpoint": {
                      "browseEndpoint": {
                        "browseId": "SPunlimited",
                        "params": "kgMXShUIBhIRdW5saW1pdGVkLUItbXVzaWM%3D",
                        "canonicalBaseUrl": "/music_premium"
                      }
                    }
                  }
                },
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "MONETIZATION_ON" },
                    "title": { "runs": [{ "text": "Paid memberships" }] },
                    "navigationEndpoint": {
                      "urlEndpoint": { "url": "https://www.youtube.com/paid_memberships" }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(false, InnertubeParser.parseAccountPremiumState(json))
        assertFalse(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `localized upsell detected via SPunlimited params without canonicalBaseUrl`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "title": { "runs": [{ "text": "Obtenir Music Premium" }] },
                    "navigationEndpoint": {
                      "browseEndpoint": {
                        "browseId": "SPunlimited",
                        "params": "kgMXShUIBhIRdW5saW1pdGVkLUItbXVzaWM%3D"
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(false, InnertubeParser.parseAccountPremiumState(json))
        assertFalse(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `premium account with paid_memberships url and no upsell is detected as premium`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "MONETIZATION_ON" },
                    "title": { "runs": [{ "text": "Paid memberships" }] },
                    "navigationEndpoint": {
                      "urlEndpoint": { "url": "https://www.youtube.com/paid_memberships" }
                    }
                  }
                },
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "SETTINGS" },
                    "title": { "runs": [{ "text": "Settings" }] }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(true, InnertubeParser.parseAccountPremiumState(json))
        assertTrue(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `premium account with SPunlimited paid_memberships browse target is detected as premium`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "UNLIMITED" },
                    "title": { "runs": [{ "text": "Paid memberships" }] },
                    "navigationEndpoint": {
                      "browseEndpoint": {
                        "browseId": "SPunlimited",
                        "canonicalBaseUrl": "/paid_memberships"
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(true, InnertubeParser.parseAccountPremiumState(json))
        assertTrue(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `minimal menu without items is inconclusive and defaults to not premium`() {
        val json = Json.parseToJsonElement(accountMenu(""))
        assertNull(InnertubeParser.parseAccountPremiumState(json))
        assertFalse(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `premium account with SPunlimited UNLIMITED icon and Paid memberships title is detected as premium`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "UNLIMITED" },
                    "title": { "runs": [{ "text": "Paid memberships" }] },
                    "navigationEndpoint": {
                      "browseEndpoint": {
                        "browseId": "SPunlimited"
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(true, InnertubeParser.parseAccountPremiumState(json))
        assertTrue(InnertubeParser.parseAccount(json)!!.isPremium)
    }

    @Test
    fun `menu with only generic items is inconclusive`() {
        val json = Json.parseToJsonElement(
            accountMenu(
                """
                {
                  "compactLinkRenderer": {
                    "icon": { "iconType": "SETTINGS" },
                    "title": { "runs": [{ "text": "Settings" }] }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(InnertubeParser.parseAccountPremiumState(json))
        assertFalse(InnertubeParser.parseAccount(json)!!.isPremium)
    }
}
