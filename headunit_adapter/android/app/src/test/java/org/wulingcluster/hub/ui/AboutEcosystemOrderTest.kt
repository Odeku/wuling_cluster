package org.wulingcluster.hub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutEcosystemOrderTest {
    @Test
    fun contributorsMatchExpectedRoster() {
        assertEquals(
            listOf(
                "50car开发者：亮哥(syloox)",
                "hplay、wuling、mate开发者：橘子王(H-BL)",
                "wcast、wplay开发者：悲伤的洋芋粑(lihangpotato)",
                "菱粉桌面开发者：stargazer(Fromnowon)",
                "哨了个兵开发者：#ccffee(ccffee-jc)",
                "F410S 宝骏云海适配开发者：hanwei87",
                "什么都会的：电筒猫（猫姐）",
            ),
            AboutEcosystemData.contributors.map { it.displayText },
        )
        assertTrue(AboutEcosystemData.contributors.single { it.name == "电筒猫（猫姐）" }.nonCode)
    }

    @Test
    fun groupsPlaceWulingLinkLastWithUpdatedCopy() {
        assertEquals(
            listOf("1092334229", "1071294032", "1035045046"),
            AboutEcosystemData.groups.map { it.qqGroup },
        )
        val lingfans = AboutEcosystemData.groups[0]
        val wuling = AboutEcosystemData.groups[2]
        assertEquals("菱粉桌面与相关软件交流", lingfans.summary)
        assertEquals("五菱互联交流", wuling.summary)
        assertTrue(wuling.highlight.contains("iOS"))
        assertTrue(wuling.highlight.contains("橘佬"))
    }
}
