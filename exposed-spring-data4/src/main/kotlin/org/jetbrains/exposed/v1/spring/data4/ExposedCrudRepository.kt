package org.jetbrains.exposed.v1.spring.data4

import org.springframework.data.repository.ListCrudRepository
import org.springframework.data.repository.ListPagingAndSortingRepository
import org.springframework.data.repository.NoRepositoryBean
import org.springframework.transaction.annotation.Transactional

/**
 * The transaction of a derived query method that a sub-interface declares:
 *
 * - A delete method (`deleteBy…`, `removeBy…`) runs in a read-write transaction.
 * - Every other method runs in a read-only transaction.
 * - A method with its own [Transactional] uses only the settings of that annotation.
 *
 * A method joins the transaction of its caller. If that transaction is read-only, PostgreSQL and MySQL reject a delete.
 */
@NoRepositoryBean
@Transactional(readOnly = true)
interface ExposedCrudRepository<T : Any, ID : Any> :
    ExposedBaseRepository<T, ID>,
    ListCrudRepository<T, ID>,
    ListPagingAndSortingRepository<T, ID>
