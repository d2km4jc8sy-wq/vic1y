package com.example.s1client.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** CoverResolver.pickFirstContentImage 契约（2026-12-21 懒加载附件图修复） */
class CoverResolverTest {

    @Test
    fun lazyAttachmentUsesZoomfileWhenSrcIsPlaceholder() {
        val html = """<div class="pcb"><ignore_js_op>
            <img id="aimg_1" aid="1" src="static/image/common/none.gif" zoomfile="data/attachment/forum/202612/17/222954am69qzma2m2qqchx.jpg" file="data/attachment/forum/202612/17/222954am69qzma2m2qqchx.jpg" class="zoom" onclick="zoom(this, this.src)" />
        </ignore_js_op></div>"""
        assertEquals(
            "https://img.stage1st.com/forum/202612/17/222954am69qzma2m2qqchx.jpg",
            CoverResolver.pickFirstContentImage(html)
        )
    }

    @Test
    fun lazyAttachmentUsesFileAttribute() {
        val html = """<img src="static/image/common/none.gif" file="data/attachment/forum/202601/01/a.jpg">"""
        assertEquals(
            "https://img.stage1st.com/forum/202601/01/a.jpg",
            CoverResolver.pickFirstContentImage(html)
        )
    }

    @Test
    fun lazyAttachmentUsesDataOriginalOrDataSrc() {
        val origin = """<img src="static/image/common/none.gif" data-original="data/attachment/forum/202601/01/o.png">"""
        assertEquals(
            "https://img.stage1st.com/forum/202601/01/o.png",
            CoverResolver.pickFirstContentImage(origin)
        )
        val dataSrc = """<img src="static/image/common/none.gif" data-src="https://img.stage1st.com/forum/202601/01/d.jpg">"""
        assertEquals(
            "https://img.stage1st.com/forum/202601/01/d.jpg",
            CoverResolver.pickFirstContentImage(dataSrc)
        )
    }

    @Test
    fun plainHttpImageStillWorks() {
        val html = """<p>文字</p><img src="https://img.stage1st.com/forum/202402/03/230839uvrnvrdr4n2koobz.png">"""
        assertEquals(
            "https://img.stage1st.com/forum/202402/03/230839uvrnvrdr4n2koobz.png",
            CoverResolver.pickFirstContentImage(html)
        )
    }

    @Test
    fun avatarsSmileysAndCommonIconsAreExcluded() {
        val html = """
            <img src="https://avatar.stage1st.com/000/57/87/40_avatar_small.jpg">
            <img class="authicn vm" src="https://static.stage1st.com/image/common/online_member.gif">
            <img src="static/image/smiley/animal/001.png">
            <img src="static/image/common/none.gif" file="static/image/common/none.gif">
            <img src="static/image/s1/logo.png">
        """.trimIndent()
        assertNull(CoverResolver.pickFirstContentImage(html))
    }

    @Test
    fun avatarWithLazyAttrStillExcludedButNextContentImageFound() {
        val html = """
            <img src="https://avatar.stage1st.com/noavatar.svg" file="https://img.stage1st.com/forum/avatar_fake.jpg">
            <img src="static/image/common/none.gif" file="data/attachment/forum/202601/01/real.jpg">
        """.trimIndent()
        assertEquals(
            "https://img.stage1st.com/forum/202601/01/real.jpg",
            CoverResolver.pickFirstContentImage(html)
        )
    }

    @Test
    fun blankOrProtocolRelativeIsIgnored() {
        assertNull(CoverResolver.pickFirstContentImage(""))
        assertNull(CoverResolver.pickFirstContentImage("""<img src="//img.stage1st.com/x.jpg">"""))
    }
}
