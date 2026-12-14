# Exposed-Spring-R2DBC

This Spring Boot 4 based project uses Exposed with R2DBC for CRUD (Create, Read, Update, Delete) operations.

* [`UsersTable.kt`](src/main/kotlin/domain/UsersTable.kt) and [`IssuesTable.kt`](src/main/kotlin/domain/IssuesTable.kt) describe the database schema, in which
  each issue references the user it is assigned to. If you need to modify the structure,  ensure you understand the existing design first.
* [`UserService.kt`](src/main/kotlin/service/UserService.kt) handles CRUD operations for user domains. This class determines transaction boundaries through `@Transactional`
  on suspend functions, fetches data using Exposed DSL, and handles Domain objects. Creating a user along with their issues shows how all statements
  in a transaction are rolled back if one of them fails, which happens when two of the issues have the same title.
* [`IssueService.kt`](src/main/kotlin/service/IssueService.kt) handles CRUD operations for issue domains in the same way, including a query that joins both tables.
* [`UserController.kt`](src/main/kotlin/controller/UserController.kt) defines various endpoints that handle CRUD and call `UserService` to process requests.
* [`IssueController.kt`](src/main/kotlin/controller/IssueController.kt) defines various endpoints that handle CRUD and call `IssueService` to process requests.
* [`ControllerExceptionHandler.kt`](src/main/kotlin/controller/ControllerExceptionHandler.kt) responds with a conflict status when a request violates
  a database constraint.
* [`application.yml`](src/main/resources/application.yml) configures the R2DBC connection and sets `spring.exposed.generate-ddl`, so that the database schema
  is initialized when the application is run.
* [`Application.kt`](src/main/kotlin/Application.kt): Starts the application and defines a custom database configuration bean, which replaces the default one
  provided by the Exposed starter's `ExposedReactiveAutoConfiguration`. The custom configuration sets a logger, so that every executed SQL statement
  is shown in the application's output. This could have similarly been done by setting `spring.exposed.show-sql`.

## Run

The sample connects to a PostgreSQL database named `sample_db` on `localhost:5432`, using the credentials set in
[`application.yml`](src/main/resources/application.yml). To start a database with Docker, use the following command:

```bash
docker run --name exposed-sample-db -e POSTGRES_DB=sample_db -e POSTGRES_PASSWORD=postgres -p 5432:5432 -d postgres:18
```

To run the sample, execute the following command from the sample's root directory:

```bash
./gradlew bootRun
```

## Test

* [`ApplicationTest.kt`](src/test/kotlin/ApplicationTest.kt) is a base class of all tests, which starts the application along with its own PostgreSQL database
  using Testcontainers.
* [`UserControllerTest.kt`](src/test/kotlin/UserControllerTest.kt) and [`IssueControllerTest.kt`](src/test/kotlin/IssueControllerTest.kt) call all the user and issue endpoints
  over HTTP.
* [`DatabaseConfigTest.kt`](src/test/kotlin/DatabaseConfigTest.kt) checks that the custom database configuration is used by Exposed, by reading the logged SQL statements.

To execute the tests, run the following command from the sample's root directory:

```bash
./gradlew test
```

Docker must be running to execute the tests.

## Build a native image

You can build the sample as a GraalVM native image. The Exposed starter registers the runtime hints that Exposed needs,
so the sample does not have to define any hints itself.

### Change how the schema is created

Before building a native image, you must remove `spring.exposed.generate-ddl` from the sample. This property finds the tables
to create by scanning the classpath when the application starts, which is not possible in a native image. If the property
remains, no table(s) will be found and no schema will be generated.

1. Remove the `spring.exposed.generate-ddl` property from [`application.yml`](src/main/resources/application.yml).
2. Add a class that extends the starter's `DatabaseInitializer` and creates the schema by referring to the tables directly:

```kotlin
@Component
internal class SchemaInitializer(
    applicationContext: ApplicationContext,
    transactionManager: SpringReactiveTransactionManager,
) : DatabaseInitializer(applicationContext, emptyList(), TransactionalOperator.create(transactionManager)) {

    override suspend fun initializeSchema() {
        SchemaUtils.create(UsersTable, IssuesTable)
    }
}
```

`initializeSchema()` is invoked in a transaction when the application starts, before it accepts any requests.

### Build and run the image

Docker must be running to build the image, but GraalVM does not need to be installed.
To build the image, run the following command from the sample's root directory:

```bash
./gradlew bootBuildImage
```

This creates an image named `exposed-spring-r2dbc:1.0.0`. The application in the container cannot reach a database on
`localhost`, so the following commands start the database and the application on the same Docker network instead, and
override the connection url of the application:

```bash
docker network create exposed-sample-net
docker run --name exposed-sample-db --network exposed-sample-net -e POSTGRES_DB=sample_db -e POSTGRES_PASSWORD=postgres -d postgres:18
docker run --network exposed-sample-net -p 8080:8080 -e SPRING_R2DBC_URL=r2dbc:postgresql://exposed-sample-db:5432/sample_db exposed-spring-r2dbc:1.0.0
```
