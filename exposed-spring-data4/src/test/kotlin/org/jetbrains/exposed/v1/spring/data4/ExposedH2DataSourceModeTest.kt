package org.jetbrains.exposed.v1.spring.data4

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import javax.sql.DataSource

@SpringJUnitConfig(SpringDataExposedTestConfiguration::class)
class ExposedH2DataSourceModeTest {
    @Autowired
    private lateinit var dataSource: DataSource

    @Test
    fun `test datasource uses configured H2 mode`() {
        val mode = when (System.getProperty("exposed.test.dialects", "H2_V2")) {
            "H2_V2_MYSQL" -> "MySQL"
            "H2_V2_MARIADB" -> "MariaDB"
            "H2_V2_PSQL" -> "PostgreSQL"
            "H2_V2_ORACLE" -> "Oracle"
            "H2_V2_SQLSERVER" -> "MSSQLServer"
            else -> "REGULAR"
        }
        val actualMode = dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'MODE'"
                ).use { resultSet ->
                    check(resultSet.next())
                    resultSet.getString(1)
                }
            }
        }

        assertEquals(mode, actualMode)
    }
}
