package org.jetbrains.exposed.v1.spring.data4.repository

import org.jetbrains.exposed.v1.spring.data4.ExposedBaseRepository
import org.jetbrains.exposed.v1.spring.data4.auditing.ExposedAuditingRegistrar
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedMappingContext
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring7.transaction.SpringTransactionManager
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBeanProvider
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.mapping.callback.EntityCallbacks
import org.springframework.data.repository.core.support.RepositoryFactorySupport
import org.springframework.data.repository.core.support.TransactionalRepositoryFactoryBeanSupport
import org.springframework.transaction.PlatformTransactionManager

internal class ExposedRepositoryFactoryBean<T : ExposedBaseRepository<S, ID>, S : Any, ID : Any>(
    repositoryInterface: Class<T>
) : TransactionalRepositoryFactoryBeanSupport<T, S, ID>(repositoryInterface) {
    private var mappingContext: ExposedMappingContext? = null

    /** The table registry of the application context, empty if there is none. */
    var tables: ExposedTableRegistry = ExposedTableRegistry.EMPTY
        private set

    private var entityCallbacks: EntityCallbacks? = null
    private var eventPublisher: ApplicationEventPublisher? = null
    private var auditing: Boolean = false
    private var transactionManagerBeanName: String = "transactionManager"
    private var transactionManager: PlatformTransactionManager? = null

    override fun setTransactionManager(transactionManager: String) {
        super.setTransactionManager(transactionManager)
        transactionManagerBeanName = transactionManager
    }

    override fun setBeanFactory(beanFactory: BeanFactory) {
        super.setBeanFactory(beanFactory)
        val transactionManager = beanFactory.getBean(transactionManagerBeanName, PlatformTransactionManager::class.java)
        require(transactionManager is SpringTransactionManager) {
            "Transaction manager '$transactionManagerBeanName' must be an Exposed SpringTransactionManager, but was " +
                transactionManager::class.qualifiedName
        }
        this.transactionManager = transactionManager
        mappingContext = beanFactory.getBeanProvider<ExposedMappingContext>().ifAvailable
        tables = beanFactory.getBeanProvider<ExposedTableRegistry>().ifAvailable ?: ExposedTableRegistry.EMPTY
        entityCallbacks = EntityCallbacks.create(beanFactory)
        auditing = beanFactory.containsBean(ExposedAuditingRegistrar.AUDITING_HANDLER_BEAN_NAME)
    }

    override fun setApplicationEventPublisher(publisher: ApplicationEventPublisher) {
        super.setApplicationEventPublisher(publisher)
        eventPublisher = publisher
    }

    override fun doCreateRepositoryFactory(): RepositoryFactorySupport = ExposedRepositoryFactory(
        mappingContext = mappingContext ?: ExposedMappingContext(),
        tables = tables,
        entityCallbacks = entityCallbacks,
        eventPublisher = eventPublisher,
        auditing = auditing,
        transactionManager = transactionManager,
    )
}
