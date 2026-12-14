package org.jetbrains.exposed.v1.spring.data4.query

import org.jetbrains.exposed.v1.spring.data4.mapping.ProjectionResolver
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.data.annotation.QueryAnnotation
import org.springframework.data.projection.ProjectionFactory
import org.springframework.data.repository.core.NamedQueries
import org.springframework.data.repository.core.RepositoryMetadata
import org.springframework.data.repository.query.DefaultParameters
import org.springframework.data.repository.query.QueryLookupStrategy
import org.springframework.data.repository.query.QueryMethod
import org.springframework.data.repository.query.RepositoryQuery
import java.lang.reflect.Method

internal class ExposedQueryLookupStrategy(
    private val projectionResolverFor: (RepositoryMetadata) -> ProjectionResolver<Any, Any>,
) : QueryLookupStrategy {
    override fun resolveQuery(
        method: Method,
        metadata: RepositoryMetadata,
        factory: ProjectionFactory,
        namedQueries: NamedQueries
    ): RepositoryQuery {
        require(!AnnotatedElementUtils.hasAnnotation(method, QueryAnnotation::class.java)) {
            "Query-annotated methods are not supported by Exposed repositories: ${method.toGenericString()}"
        }
        val queryMethod = QueryMethod(method, metadata, factory) { DefaultParameters(it) }
        return PartTreeExposedQuery(queryMethod, projectionResolverFor(metadata))
    }
}
