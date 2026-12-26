package org.jetbrains.exposed.v1.tests.shared.ddl

import org.jetbrains.exposed.v1.core.SqlView
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.tests.DatabaseTestsBase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SqlViewTests : DatabaseTestsBase() {
    @Test
    fun testCreateQueryAndDropView() {
        val authors = object : Table("authors") {
            val name = varchar("name", 50)
            val category = varchar("category", 50)
        }
        val selected = object : Table("selected_authors") {
            val author = varchar("order", 50)
        }

        withTables(authors) {
            val query = authors.select(authors.name).where { authors.category eq "Children's books" }
            val view = SqlView(selected, query)
            exec(view.ddl.single())
            try {
                authors.insert {
                    it[name] = "Alice"
                    it[category] = "Children's books"
                }
                authors.insert {
                    it[name] = "Bob"
                    it[category] = "Travel"
                }
                assertEquals(listOf("Alice"), view.table.selectAll().map { it[view.table.author] })

                view.modifyStatement().forEach { exec(it) }
                assertEquals(1L, view.table.selectAll().count())
            } finally {
                exec(view.dropStatement().single())
            }
        }
    }
}
