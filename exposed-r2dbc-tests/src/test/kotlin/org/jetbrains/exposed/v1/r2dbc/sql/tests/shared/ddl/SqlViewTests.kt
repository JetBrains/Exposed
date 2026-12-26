package org.jetbrains.exposed.v1.r2dbc.sql.tests.shared.ddl

import org.jetbrains.exposed.v1.core.SqlView
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.tests.R2dbcDatabaseTestsBase
import org.jetbrains.exposed.v1.r2dbc.tests.shared.assertEquals
import org.junit.jupiter.api.Test

class SqlViewTests : R2dbcDatabaseTestsBase() {
    @Test
    fun testViewWithInferredColumnNames() {
        val books = object : Table("books") {
            val available = bool("available")
        }
        withTables(books) {
            val view = SqlView(Table("available_books"), books.selectAll().where { books.available eq true })
            exec(view.ddl.single())
            try {
                books.insert { it[available] = true }
                books.insert { it[available] = false }
                assertEquals(1L, view.table.select(intLiteral(1)).count())
            } finally {
                exec(view.dropStatement().single())
            }
        }
    }
}
