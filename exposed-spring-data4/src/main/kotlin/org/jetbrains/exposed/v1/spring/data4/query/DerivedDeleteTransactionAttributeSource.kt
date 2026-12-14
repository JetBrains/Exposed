package org.jetbrains.exposed.v1.spring.data4.query

import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.data.repository.core.RepositoryInformation
import org.springframework.data.repository.query.parser.PartTree
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.DefaultTransactionAttribute
import org.springframework.transaction.interceptor.TransactionAttribute
import org.springframework.transaction.interceptor.TransactionAttributeSource
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives the derived delete methods (`deleteBy…`, `removeBy…`) of a repository a read-write transaction.
 *
 * The repository interfaces are `@Transactional(readOnly = true)`, so the transaction interceptor of Spring Data starts
 * a read-only transaction for a query method without its own annotation. PostgreSQL and MySQL reject a `DELETE` in it.
 * An interceptor with this source runs before that interceptor, so the read-only transaction joins the read-write one.
 *
 * A derived delete method with its own [Transactional] gets no attribute: only its annotation applies.
 */
internal class DerivedDeleteTransactionAttributeSource(private val information: RepositoryInformation) : TransactionAttributeSource {
    private val readWrite = DefaultTransactionAttribute()
    private val derivedDeletes = ConcurrentHashMap<Method, Boolean>()

    override fun getTransactionAttribute(method: Method, targetClass: Class<*>?): TransactionAttribute? =
        readWrite.takeIf { derivedDeletes.computeIfAbsent(method, ::isDerivedDelete) }

    private fun isDerivedDelete(method: Method): Boolean =
        information.isQueryMethod(method) &&
            !AnnotatedElementUtils.hasAnnotation(method, Transactional::class.java) &&
            PartTree(method.name, information.domainType).isDelete
}
