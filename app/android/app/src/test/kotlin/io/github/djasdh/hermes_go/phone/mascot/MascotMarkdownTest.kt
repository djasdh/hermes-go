package io.github.djasdh.hermes_go.phone.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 悬浮输入框 Markdown 解析：与对话首页保持同一组常用语法。 */
class MascotMarkdownTest {
    @Test fun parsesHeadingsParagraphsAndInlineStyles() {
        val blocks = MascotMarkdown.parse("# 标题\n\n正文 **粗体** 和 *斜体*、~~删除~~、==高亮== 与 `code`。")
        assertEquals(2, blocks.size)
        val heading = blocks[0] as MarkdownBlock.Heading
        assertEquals(1, heading.level)
        assertEquals(listOf(MarkdownInline("标题")), heading.inlines)

        val paragraph = blocks[1] as MarkdownBlock.Paragraph
        assertEquals(
            listOf(
                MarkdownInline("正文 "),
                MarkdownInline("粗体", bold = true),
                MarkdownInline(" 和 "),
                MarkdownInline("斜体", italic = true),
                MarkdownInline("、"),
                MarkdownInline("删除", strike = true),
                MarkdownInline("、"),
                MarkdownInline("高亮", highlight = true),
                MarkdownInline(" 与 "),
                MarkdownInline("code", code = true),
                MarkdownInline("。"),
            ),
            paragraph.inlines,
        )
    }

    @Test fun parsesFencedCodeBlocksWithAndWithoutLanguageAndUnclosedFence() {
        val blocks = MascotMarkdown.parse("```dart\nfinal x = 1;\n```\n\n~~~\nplain\n~~~\n\n```kotlin\nval y = 2")
        assertEquals(3, blocks.size)
        assertEquals(MarkdownBlock.CodeBlock("dart", "final x = 1;"), blocks[0])
        assertEquals(MarkdownBlock.CodeBlock(null, "plain"), blocks[1])
        assertEquals(MarkdownBlock.CodeBlock("kotlin", "val y = 2"), blocks[2])
    }

    @Test fun parsesListsQuotesRulesAndTables() {
        val blocks = MascotMarkdown.parse(
            "- 第一\n- **第二**\n\n1. 甲\n2. 乙\n\n> 引用 `code`\n\n---\n\n| 列 | 值 |\n| --- | --- |\n| A | **B** |",
        )
        assertEquals(5, blocks.size)

        val unordered = blocks[0] as MarkdownBlock.ListBlock
        assertFalse(unordered.ordered)
        assertEquals(2, unordered.items.size)
        assertEquals(listOf(MarkdownInline("第一")), unordered.items[0].inlines)
        assertEquals(listOf(MarkdownInline("第二", bold = true)), unordered.items[1].inlines)

        val ordered = blocks[1] as MarkdownBlock.ListBlock
        assertTrue(ordered.ordered)
        assertEquals(1, ordered.start)
        assertEquals(listOf(1, 2), ordered.items.map { it.number })

        val quote = blocks[2] as MarkdownBlock.Quote
        val quoteParagraph = quote.blocks.single() as MarkdownBlock.Paragraph
        assertEquals(
            listOf(MarkdownInline("引用 "), MarkdownInline("code", code = true)),
            quoteParagraph.inlines,
        )
        assertEquals(MarkdownBlock.Rule, blocks[3])

        val table = blocks[4] as MarkdownBlock.Table
        assertEquals(listOf(listOf(MarkdownInline("列")), listOf(MarkdownInline("值"))), table.header)
        assertEquals(
            listOf(listOf(listOf(MarkdownInline("A")), listOf(MarkdownInline("B", bold = true)))),
            table.rows,
        )
    }

    @Test fun parsesSafeLinksAndRejectsUnsafeSchemes() {
        val inlines = MascotMarkdown.parseInline("[文档](https://example.com/a) [坏](javascript:alert(1)) https://example.org/x。")
        assertEquals(
            listOf(
                MarkdownInline("文档", link = "https://example.com/a"),
                MarkdownInline(" 坏 "),
                MarkdownInline("https://example.org/x", link = "https://example.org/x"),
                MarkdownInline("。"),
            ),
            inlines,
        )
    }

    @Test fun escapesMarkdownAndKeepsUnclosedDelimitersLiteral() {
        val inlines = MascotMarkdown.parseInline("\\*不是斜体\\* *未闭合")
        assertEquals(listOf(MarkdownInline("*不是斜体* *未闭合")), inlines)
    }

    @Test fun underscoreEmphasisDoesNotSplitSnakeCase() {
        val inlines = MascotMarkdown.parseInline("snake_case_name 和 _斜体_")
        assertEquals(
            listOf(MarkdownInline("snake_case_name 和 "), MarkdownInline("斜体", italic = true)),
            inlines,
        )
    }

    @Test fun parsesHeadingLevelsAndBoldItalicCombination() {
        val blocks = MascotMarkdown.parse("### 三级 ***粗斜***\n\n#### 四级")
        assertEquals(2, blocks.size)
        val h3 = blocks[0] as MarkdownBlock.Heading
        assertEquals(3, h3.level)
        assertEquals(
            listOf(MarkdownInline("三级 "), MarkdownInline("粗斜", bold = true, italic = true)),
            h3.inlines,
        )
        assertEquals(4, (blocks[1] as MarkdownBlock.Heading).level)
    }
}
