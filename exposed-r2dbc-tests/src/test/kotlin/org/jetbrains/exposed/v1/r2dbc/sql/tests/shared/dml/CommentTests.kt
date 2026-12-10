package org.jetbrains.exposed.v1.r2dbc.sql.tests.shared.dml

import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.tests.R2dbcDatabaseTestsBase
import org.jetbrains.exposed.v1.r2dbc.tests.shared.expectException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/* EXPOSED-1121 query comment() did not neutralize block comment delimiters, enabling SQL injection */
class CommentTests : R2dbcDatabaseTestsBase() {
    @Test
    fun testCommentRejectsBlockCommentDelimiters() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val contentsWithDelimiters = listOf(
                "trace */ (SELECT id FROM commentTester) AS leaked, /* ",
                "trace /* (SELECT id FROM commentTester) AS leaked "
            )

            for (content in contentsWithDelimiters) {
                expectException<IllegalArgumentException> {
                    tester.selectAll().comment(content)
                }
            }
        }
    }

    @Test
    fun testAdjustCommentsRejectsBlockCommentDelimiters() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val contentsWithDelimiters = listOf(
                "trace */ (SELECT id FROM commentTester) AS leaked, /* ",
                "trace /* (SELECT id FROM commentTester) AS leaked "
            )

            for (content in contentsWithDelimiters) {
                expectException<IllegalArgumentException> {
                    tester.selectAll().adjustComments(AbstractQuery.CommentPosition.BACK, content)
                }
            }
        }
    }

    @Test
    fun testPrepareSQLRejectsUnvalidatedCommentContent() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val contentsWithDelimiters = listOf(
                "trace */ (SELECT id FROM commentTester) AS leaked, /* ",
                "trace /* (SELECT id FROM commentTester) AS leaked "
            )

            for (content in contentsWithDelimiters) {
                val query = tester.selectAll()

                @Suppress("UNCHECKED_CAST")
                val comments = query.comments as MutableMap<AbstractQuery.CommentPosition, String>
                comments[AbstractQuery.CommentPosition.FRONT] = content

                expectException<IllegalArgumentException> {
                    query.prepareSQL(this, false)
                }
            }
        }
    }

    /* EXPOSED-1121 executable-comment prefixes run only when placed directly after the opening delimiter, and a
       trailing slash can only nest with the closing delimiter; the padded render prevents both at every entry point */
    @Test
    fun testCommentWithExecutablePrefixIsRenderedInertAtEveryEntryPoint() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val originalSql = tester.selectAll().prepareSQL(this, false)
            val dangerousPrefixes = listOf(
                "!50000 (SELECT id FROM commentTester) AS leaked",
                "M! (SELECT id FROM commentTester) AS leaked",
                "M100001 (SELECT id FROM commentTester) AS leaked",
                "trace/"
            )

            for (content in dangerousPrefixes) {
                val commentedSql = tester.selectAll().comment(content).prepareSQL(this, false)
                assertEquals("/* $content */ $originalSql", commentedSql)

                val adjustedSql = tester.selectAll()
                    .adjustComments(AbstractQuery.CommentPosition.FRONT, content)
                    .prepareSQL(this, false)
                assertEquals("/* $content */ $originalSql", adjustedSql)

                val bypassedQuery = tester.selectAll()

                @Suppress("UNCHECKED_CAST")
                val comments = bypassedQuery.comments as MutableMap<AbstractQuery.CommentPosition, String>
                comments[AbstractQuery.CommentPosition.FRONT] = content
                assertEquals("/* $content */ $originalSql", bypassedQuery.prepareSQL(this, false))
            }
        }
    }

    /* EXPOSED-1121 a leading '+' is the optimizer-hint prefix and must stay directly after the opening delimiter */
    @Test
    fun testCommentWithOptimizerHintPrefixKeepsHintFormat() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val originalSql = tester.selectAll().prepareSQL(this, false)
            val hint = "+ MAX_EXECUTION_TIME(1000) "

            assertEquals("/*$hint */ $originalSql", tester.selectAll().comment(hint).prepareSQL(this, false))
            assertEquals(
                "/*$hint */ $originalSql",
                tester.selectAll().adjustComments(AbstractQuery.CommentPosition.FRONT, hint).prepareSQL(this, false)
            )
        }
    }

    /* EXPOSED-1121 a trailing '/' must not combine with the closing delimiter even in the hint branch */
    @Test
    fun testCommentWithHintPrefixAndTrailingSlashIsRenderedClosed() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val originalSql = tester.selectAll().prepareSQL(this, false)

            assertEquals(
                "/*+ hint/ */ $originalSql",
                tester.selectAll().comment("+ hint/").prepareSQL(this, false)
            )
        }
    }

    /* EXPOSED-1121 only the exact delimiter sequences are rejected; single '*' and '/' characters stay allowed */
    @Test
    fun testCommentWithSafeCharactersIsRenderedAsBlockComment() {
        withDb {
            val tester = object : IntIdTable("commentTester") {}
            val originalSql = tester.selectAll().prepareSQL(this, false)

            assertEquals(
                "/* trace_id/42* */ $originalSql",
                tester.selectAll().comment("trace_id/42*").prepareSQL(this, false)
            )
        }
    }
}
