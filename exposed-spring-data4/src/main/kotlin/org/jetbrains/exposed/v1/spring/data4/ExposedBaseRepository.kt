package org.jetbrains.exposed.v1.spring.data4

import org.springframework.data.repository.NoRepositoryBean
import org.springframework.data.repository.Repository
import org.springframework.transaction.annotation.Transactional

/** Base interface for Exposed repositories that need query access without the CRUD operations. */
@NoRepositoryBean
@Transactional(readOnly = true)
interface ExposedBaseRepository<T : Any, ID : Any> : Repository<T, ID>
