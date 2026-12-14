package org.jetbrains.exposed.v1.spring.data4.repository

import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.spring.data4.ExposedRepository
import org.jetbrains.exposed.v1.spring.data4.event.EntityLifecycle
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedMappingContext
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedMappings
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring.data4.query.DerivedDeleteTransactionAttributeSource
import org.jetbrains.exposed.v1.spring.data4.query.ExposedQueryLookupStrategy
import org.jetbrains.exposed.v1.spring.data4.query.QueryContextInterceptor
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.mapping.callback.EntityCallbacks
import org.springframework.data.repository.core.EntityInformation
import org.springframework.data.repository.core.RepositoryInformation
import org.springframework.data.repository.core.RepositoryMetadata
import org.springframework.data.repository.core.support.PersistentEntityInformation
import org.springframework.data.repository.core.support.RepositoryFactorySupport
import org.springframework.data.repository.query.QueryLookupStrategy
import org.springframework.data.repository.query.ValueExpressionDelegate
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.interceptor.TransactionAttributeSourceAdvisor
import org.springframework.transaction.interceptor.TransactionInterceptor
import java.util.*

/**
 * Creates Exposed repositories. Their entity callbacks come from [entityCallbacks], their lifecycle events are published
 * through [eventPublisher]; with [auditing], updates keep the stored `@CreatedDate` / `@CreatedBy` values.
 * The to-many relations of their entities are looked up among the [tables].
 * With a [transactionManager], derived delete methods run in a read-write transaction, see [DerivedDeleteTransactionAttributeSource].
 */
internal class ExposedRepositoryFactory(
    private val mappingContext: ExposedMappingContext = ExposedMappingContext(),
    val tables: ExposedTableRegistry = ExposedTableRegistry.EMPTY,
    private val entityCallbacks: EntityCallbacks? = null,
    private val eventPublisher: ApplicationEventPublisher? = null,
    private val auditing: Boolean = false,
    private val transactionManager: TransactionManager? = null,
) : RepositoryFactorySupport() {
    // created on first use, the projection factory of RepositoryFactorySupport is configured after construction
    private val mappings by lazy {
        ExposedMappings(
            mappingContext = mappingContext,
            tables = tables,
            projectionFactory = projectionFactory,
            lifecycle = { table -> EntityLifecycle(table, entityCallbacks, eventPublisher) },
            keepCreatedOnUpdate = auditing,
        )
    }

    init {
        addRepositoryProxyPostProcessor { proxyFactory, information ->
            if (information.repositoryInterface.methods.any { it.isDefault }) {
                proxyFactory.addAdvice(QueryContextInterceptor(projectionResolverFor(information)))
            }
        }
        if (transactionManager != null) {
            addRepositoryProxyPostProcessor { proxyFactory, information ->
                val interceptor = TransactionInterceptor(transactionManager, DerivedDeleteTransactionAttributeSource(information))
                proxyFactory.addAdvisor(TransactionAttributeSourceAdvisor(interceptor))
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun getTargetRepository(metadata: RepositoryInformation): Any = SimpleExposedRepository(
        entityInformation = getEntityInformation(metadata) as EntityInformation<Any, Any>,
        projectionResolver = projectionResolverFor(metadata),
    )

    override fun getRepositoryBaseClass(metadata: RepositoryMetadata): Class<*> = SimpleExposedRepository::class.java

    override fun getEntityInformation(metadata: RepositoryMetadata): EntityInformation<*, *> =
        PersistentEntityInformation<Any, Any>(projectionResolverFor(metadata).metadata.persistentEntity)

    override fun getQueryLookupStrategy(key: QueryLookupStrategy.Key?, valueExpressionDelegate: ValueExpressionDelegate): Optional<QueryLookupStrategy> =
        Optional.of(ExposedQueryLookupStrategy(::projectionResolverFor))

    @Suppress("UNCHECKED_CAST")
    private fun projectionResolverFor(metadata: RepositoryMetadata) = mappings.resolver(tableFor(metadata), metadata.domainType)

    @Suppress("UNCHECKED_CAST")
    private fun tableFor(metadata: RepositoryMetadata): IdTable<Any> {
        val annotation = checkNotNull(metadata.repositoryInterface.getAnnotation(ExposedRepository::class.java)) {
            "@ExposedRepository not found on ${metadata.repositoryInterface.name}"
        }
        val table = checkNotNull(annotation.table.objectInstance) { "${annotation.table.qualifiedName} must be an object" }
        require(table !is CompositeIdTable) {
            "CompositeIdTable is not supported by Exposed repositories: ${annotation.table.qualifiedName}"
        }
        return table as IdTable<Any>
    }
}
