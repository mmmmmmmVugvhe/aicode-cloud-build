package com.aicode.feature.agent.domain.team

import org.junit.Assert.assertEquals
import org.junit.Test

class TeamModelSelectionTest {
    private val advertisedModels = listOf(
        "sn-sensenova-6-8-flash-lite",
        "sn-qwen4-max",
        "sn-glm-5-3",
        "sn-kimi-k3-1-pro",
        "sn-glm-5-3-flash",
        "sn-deepseek-v4-1-flash-1017"
    )

    @Test fun strongAndUnavailableCandidatesInheritTheActualRootModel() {
        assertEquals("root", TeamModelSelection.worker(listOf("glm-5-3"), "root", "strong"))
        assertEquals("root", TeamModelSelection.worker(listOf("another-provider-model"), "root", "light"))
    }

    @Test fun selectsOnlyAnAdvertisedModelAndKeepsItsExactId() {
        assertEquals("GLM-5-3-Flash", TeamModelSelection.worker(listOf("GLM-5-3-Flash", "glm-5-3"), "root", "light"))
        assertEquals("glm-5-3", TeamModelSelection.worker(listOf("GLM-5-3-Flash", "glm-5-3"), "root", "standard"))
    }

    @Test fun selectsPreferredModelsFromTheActualSixModelCatalog() {
        assertEquals("sn-deepseek-v4-1-flash-1017", TeamModelSelection.worker(advertisedModels, "root", "light"))
        assertEquals("sn-glm-5-3", TeamModelSelection.worker(advertisedModels, "root", "standard"))
        assertEquals(
            "sn-kimi-k3-1-pro",
            TeamModelSelection.worker(advertisedModels, "sn-kimi-k3-1-pro", "strong")
        )
    }

    @Test fun supportsOnlyKnownCandidatesWithOrWithoutTheKnownPrefix() {
        val candidates = listOf(
            "glm-5-3-flash" to "light",
            "glm-5-3" to "standard",
            "qwen-4-0-plus" to "standard",
            "deepseek-v4-1-flash" to "light",
            "deepseek-v4-1-flash-1017" to "light",
            "deepseek-v4-1-flash-1120" to "standard"
        )
        for ((candidate, tier) in candidates) {
            for (model in listOf(candidate, "sn-$candidate")) {
                assertEquals(model, TeamModelSelection.worker(listOf(model), "root", tier))
            }
        }
    }

    @Test fun matchesAliasesCaseInsensitivelyAndPreservesAdvertisedIds() {
        val candidates = listOf(
            "SN-GLM-5-3-Flash" to "light",
            "Sn-Glm-5-3" to "standard",
            "SN-QWEN-4-0-PLUS" to "standard",
            "Sn-DeepSeek-V4-1-Flash-1017" to "light"
        )
        for ((model, tier) in candidates) {
            assertEquals(model, TeamModelSelection.worker(listOf(model), "root", tier))
        }
    }

    @Test fun exactIdsWinOverEarlierAliasesOfTheSameCandidate() {
        val candidates = listOf(
            "glm-5-3-flash" to "light",
            "glm-5-3" to "standard",
            "qwen-4-0-plus" to "standard",
            "deepseek-v4-1-flash" to "light"
        )
        for ((candidate, tier) in candidates) {
            val exact = candidate.uppercase()
            assertEquals(
                exact,
                TeamModelSelection.worker(listOf("sn-$candidate", exact), "root", tier)
            )
        }
        assertEquals(
            "DEEPSEEK-V4-1-FLASH",
            TeamModelSelection.worker(
                listOf("sn-deepseek-v4-1-flash-1017", "DEEPSEEK-V4-1-FLASH"), "root", "standard"
            )
        )
    }

    @Test fun preferredAliasesWinOverExactIdsOfLowerRankedCandidates() {
        assertEquals(
            "deepseek-v4-1-flash",
            TeamModelSelection.worker(listOf("deepseek-v4-1-flash", "sn-glm-5-3-flash"), "root", "light")
        )
        assertEquals(
            "sn-glm-5-3-flash",
            TeamModelSelection.worker(listOf("sn-glm-5-3-flash"), "root", "light")
        )
        assertEquals(
            "sn-glm-5-3",
            TeamModelSelection.worker(listOf("qwen-4-0-plus", "sn-glm-5-3"), "root", "standard")
        )
    }

    @Test fun unavailablePreferredCandidatesFollowTheExistingFallbackOrder() {
        val withoutFlash = advertisedModels.filterNot { it == "sn-glm-5-3-flash" }
        assertEquals(
            "sn-deepseek-v4-1-flash-1017",
            TeamModelSelection.worker(withoutFlash, "root", "light")
        )
        assertEquals("sn-glm-5-3", TeamModelSelection.worker(listOf("sn-glm-5-3"), "root", "light"))
        assertEquals(
            "qwen-4-0-plus",
            TeamModelSelection.worker(listOf("sn-deepseek-v4-1-flash-1017", "qwen-4-0-plus"), "root", "standard")
        )
        assertEquals(
            "sn-deepseek-v4-1-flash-1017",
            TeamModelSelection.worker(listOf("sn-deepseek-v4-1-flash-1017"), "root", "standard")
        )
    }

    @Test fun emptyOrUnrelatedCatalogsInheritTheActualRootModel() {
        val unrelatedModels = advertisedModels.take(2) + advertisedModels[3]
        for (tier in listOf("light", "standard", "strong")) {
            assertEquals("Actual-Root-ID", TeamModelSelection.worker(emptyList(), "Actual-Root-ID", tier))
            assertEquals("Actual-Root-ID", TeamModelSelection.worker(unrelatedModels, "Actual-Root-ID", tier))
        }
    }

    @Test fun similarNamesAndUnrecognizedDecorationsDoNotMatch() {
        val unrelatedModels = listOf(
            "other-glm-5-3-flash",
            "sn-sn-glm-5-3-flash",
            "provider/glm-5-3-flash",
            "glm-5-3-flash-lite",
            "sn-glm-5-3-flash-preview",
            "glm-5-3-flash-1017",
            "sn-glm-5-3-1017",
            "sn-glm-5-30",
            "sn-qwen4-max",
            "sn-qwen-4-0-plus-1017",
            "sn-deepseek-v4-1-flashlight",
            "other-deepseek-v4-1-flash-1017",
            "sn-sn-deepseek-v4-1-flash-1017",
            "sn-deepseek-v4-1-flash-preview",
            "sn-deepseek-v4-1-flash-1017-preview",
            "sn-deepseek-v4-1-flash-101",
            "sn-deepseek-v4-1-flash-10170",
            "sn-deepseek-v4-1-flash-20261017",
            "sn-deepseek-v4-1-flash-１０１７",
            "sn-deepseek-v4-1-flash-1017/extra",
            " sn-glm-5-3-flash",
            "sn-glm-5-3-flash "
        )
        for (tier in listOf("light", "standard")) {
            for (model in unrelatedModels) {
                assertEquals(
                    "tier=$tier model=$model",
                    "root",
                    TeamModelSelection.worker(listOf(model), "root", tier)
                )
            }
        }
    }
}
