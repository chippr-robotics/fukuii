package com.chipprbots.ethereum.jsonrpc.graphql

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success

import io.circe.Json
import sangria.ast
import sangria.ast.AstVisitor
import sangria.ast.Document
import sangria.execution.ErrorWithResolver
import sangria.execution.Executor
import sangria.execution.HandledException
import sangria.execution.QueryAnalysisError
import sangria.execution.QueryReducer
import sangria.marshalling.ResultMarshaller
import sangria.marshalling.circe.*
import sangria.parser.QueryParser
import sangria.parser.SyntaxError
import sangria.visitor.VisitorCommand

import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.utils.Logger

/** Executes GraphQL queries against the Fukuii `GraphQLSchema`.
  *
  * Bridges Sangria's `Future`-based executor into cats-effect `IO` so call sites match the JSON-RPC handlers. Returns
  * `(statusCode, jsonBody)` — geth returns 400 when the response has any errors, 200 otherwise. Hive testcases rely on
  * this.
  */
class GraphQLService(
    graphQLContext: GraphQLContext,
    maxQueryDepth: Int = GraphQLSchema.MaxQueryDepth,
    executionTimeout: FiniteDuration = 30.seconds
)(implicit ec: ExecutionContext, @annotation.unused runtime: IORuntime)
    extends Logger:

  private val schema = GraphQLSchema.schema

  private val depthReducer = QueryReducer.rejectMaxDepth[GraphQLContext](maxQueryDepth)

  /** Parse + validate + execute a GraphQL request, returning the JSON response body and a preferred HTTP status code
    * (200 for success, 400 for query errors).
    */
  def execute(query: String, variables: Option[Json], operationName: Option[String]): IO[(Int, Json)] =
    val parsed: Either[Json, Document] = GraphQLService.guardedParse(query) match
      case Success(doc) =>
        GraphQLService.limitViolation(doc).toLeft(doc).left.map(errorEnvelope)
      case Failure(e: SyntaxError) =>
        Left(errorEnvelope(e.getMessage))
      case Failure(other) =>
        Left(errorEnvelope(other.getMessage))

    val variablesOk: Either[Json, Json] = variables.filterNot(_.isNull) match
      case None                  => Right(Json.obj())
      case Some(v) if v.isObject => Right(v)
      case Some(_)               => Left(errorEnvelope("variables must be an object"))

    parsed.flatMap(doc => variablesOk.map(doc -> _)) match
      case Left(errorJson) => IO.pure((400, errorJson))
      case Right((doc, vars)) =>
        val fut = Executor
          .execute(
            schema,
            doc,
            userContext = graphQLContext,
            operationName = operationName,
            variables = vars,
            queryReducers = List(depthReducer),
            exceptionHandler = graphQLExceptionHandler
          )
          .map(json => (statusForResult(json), json))
          .recover {
            case e: QueryAnalysisError =>
              (400, e.resolveError)
            // what sangria refuses before any resolver runs (a reducer's rejection, a variable that does not coerce, a
            // document that does not resolve) is about the request: a 400 with the `errors` body
            case e: ErrorWithResolver =>
              (400, e.resolveError)
          }
        IO.fromFuture(IO(fut)).timeout(executionTimeout).handleErrorWith { t =>
          log.error("GraphQL execution failed", t)
          IO.pure((500, errorEnvelope(s"internal error: ${t.getMessage}")))
        }

  /** Geth returns 400 whenever a GraphQL response has a non-empty `errors` array, regardless of whether the query
    * parsed successfully. Hive testcases rely on this.
    */
  private def statusForResult(json: Json): Int =
    json.hcursor.downField("errors").focus.flatMap(_.asArray) match
      case Some(arr) if arr.nonEmpty => 400
      case _                         => 200

  private def errorEnvelope(message: String): Json =
    Json.obj("errors" -> Json.arr(Json.obj("message" -> Json.fromString(message))))

  /** Emits errors in the canonical geth/graphql-java format hive testcases expect:
    * {{{
    *   "errors": [{
    *     "message": "Exception while fetching data (/<path>) : <reason>",
    *     "path": [...],
    *     "locations": [...],
    *     "extensions": {
    *       "classification": "DataFetchingException",
    *       "errorCode": <code>,        // optional
    *       "errorMessage": "<msg>"     // optional
    *     }
    *   }]
    * }}}
    * Resolvers throw [[GraphQLDataFetchingError]] to control the `errorCode` / `errorMessage` extensions. Any other
    * throwable gets wrapped as a generic DataFetchingException so hive testcases matching on the
    * `extensions.classification` string still pass.
    */
  private val graphQLExceptionHandler: sangria.execution.ExceptionHandler =
    sangria.execution.ExceptionHandler(
      onException = { case (m: ResultMarshaller, t) =>
        handledDataFetching(m, Option(t.getMessage).getOrElse("internal error"), None, None)
      },
      // Both error types are sangria `UserFacingError`s, which sangria hands to this handler and never to
      // `onException`: with only `onException` set, every one of them was rendered as its message alone, with no
      // `extensions` (so no `errorCode`, not even `classification`).
      onUserFacingError = {
        case (m: ResultMarshaller, e: GraphQLDataFetchingError) =>
          handledDataFetching(m, e.message, e.errorCode, e.errorMessage)
        case (m: ResultMarshaller, e: GraphQLUserError) =>
          // Legacy path: plain UserFacingError — wrap as DataFetchingException without codes.
          handledDataFetching(m, e.getMessage, None, None)
      }
    )

  private def handledDataFetching(
      m: ResultMarshaller,
      reason: String,
      errorCode: Option[Int],
      errorMessage: Option[String]
  ): HandledException =
    val classificationField = Vector("classification" -> m.scalarNode("DataFetchingException", "String", Set.empty))
    val codeField = errorCode.map(c => "errorCode" -> m.scalarNode(c, "Int", Set.empty)).toVector
    val msgField = errorMessage.map(em => "errorMessage" -> m.scalarNode(em, "String", Set.empty)).toVector
    val fields = classificationField ++ codeField ++ msgField
    HandledException(
      reason,
      additionalFields = fields.toMap,
      addFieldsInExtensions = true,
      addFieldsInError = false
    )

object GraphQLService:

  /** The longest query text read: a real query is a few hundred bytes and the schema's depth limit is 20, so 64 KiB is
    * far above any request while keeping a parse, a validation and an error list small.
    */
  val MaxQueryChars: Int = 64 * 1024

  /** The most operations in one document (a request runs one, named by `operationName`). */
  val MaxOperations: Int = 16

  /** The most fragment definitions in one document. */
  val MaxFragments: Int = 16

  /** The most directives in one document. A query uses `@include` and `@skip` on a field or two; sangria's validation
    * compares the directives at a location pairwise, so the count is bounded rather than the cost left to grow with it.
    */
  val MaxDirectives: Int = 64

  /** The most fields (selections of a field, counting every alias) in one document; each is validated, merged with the
    * others of its response name and resolved.
    */
  val MaxFields: Int = 1000

  /** Why `doc` is past a bound, if it is. One walk of the tree; it stops at the first bound passed. */
  private[graphql] def limitViolation(doc: Document): Option[String] =
    var operations = 0
    var fragments = 0
    var directives = 0
    var fields = 0
    var violation: Option[String] = None
    def refuse(what: String, limit: Int): VisitorCommand =
      violation = Some(s"the document has more than $limit $what")
      VisitorCommand.Break
    AstVisitor.visit(
      doc,
      AstVisitor {
        case _: ast.OperationDefinition =>
          operations += 1
          if operations > MaxOperations then refuse("operations", MaxOperations) else VisitorCommand.Continue
        case _: ast.FragmentDefinition =>
          fragments += 1
          if fragments > MaxFragments then refuse("fragment definitions", MaxFragments) else VisitorCommand.Continue
        case _: ast.Directive =>
          directives += 1
          if directives > MaxDirectives then refuse("directives", MaxDirectives) else VisitorCommand.Continue
        case _: ast.Field =>
          fields += 1
          if fields > MaxFields then refuse("fields", MaxFields) else VisitorCommand.Continue
      }
    )
    violation

  /** True when the nesting of the GraphQL text `query` is at most `maxDepth`: `{` and `[` count, except inside a
    * comment (`#` to the end of the line), a string (`"…"`, which ends at an unescaped quote or at the end of the line)
    * or a block string (`"""…"""`, in which `\"""` is an escaped delimiter). The JSON scanner of [[JsonDepthGuard]]
    * knows neither comments nor block strings: a `"` in a comment would switch its counting off for the rest of the
    * query, and braces in a comment would count (B-991). Like that scanner, this does not validate the text; it only
    * decides whether the recursive parser may be given it.
    */
  private[graphql] def withinNesting(query: String, maxDepth: Int = JsonDepthGuard.MaxDepth): Boolean =
    val n = query.length
    def lineEnd(at: Int): Boolean = query.charAt(at) == '\n' || query.charAt(at) == '\r'
    def blockQuote(at: Int): Boolean = query.startsWith("\"\"\"", at)
    var level = 0
    var ok = true
    var i = 0
    while ok && i < n do
      query.charAt(i) match
        case '#' =>
          while i < n && !lineEnd(i) do i += 1
        case '"' if blockQuote(i) =>
          i += 3
          while i < n && !blockQuote(i) do i += (if query.startsWith("\\\"\"\"", i) then 4 else 1)
          i += 2 // onto the last quote of the closing delimiter
        case '"' =>
          i += 1
          while i < n && query.charAt(i) != '"' && !lineEnd(i) do i += (if query.charAt(i) == '\\' then 2 else 1)
        case '{' | '[' =>
          level += 1
          ok = level <= maxDepth
        case '}' | ']' => if level > 0 then level -= 1
        case _         => ()
      i += 1
    ok

  /** The query text, parsed once its nesting is within the shared bound (the parser recurses per selection set). */
  private[graphql] def guardedParse(query: String): scala.util.Try[Document] =
    if query.length > MaxQueryChars then
      scala.util.Failure(new IllegalArgumentException(s"the query is longer than $MaxQueryChars characters"))
    else if withinNesting(query) then QueryParser.parse(query)
    else scala.util.Failure(new IllegalArgumentException(JsonDepthGuard.Message))

  /** Parses an incoming HTTP body into a GraphQL request. Accepts:
    *   - `application/json` with `{"query": "...", "variables": {...}, "operationName": "..."}`
    *   - Raw `application/graphql` where the body is just the query string.
    */
  final case class GraphQLRequest(query: String, variables: Option[Json], operationName: Option[String])

  def parseJsonBody(body: String): Either[String, GraphQLRequest] =
    if !JsonDepthGuard.withinDepth(body) then Left(JsonDepthGuard.Message)
    else parseBounded(body)

  private def parseBounded(body: String): Either[String, GraphQLRequest] =
    io.circe.parser.parse(body) match
      case Left(err) => Left(s"invalid JSON body: ${err.message}")
      case Right(json) =>
        val cursor = json.hcursor
        cursor.get[String]("query") match
          case Left(e) => Left(s"missing 'query' field: ${e.message}")
          case Right(q) =>
            val variables = cursor.downField("variables").focus.filterNot(_.isNull)
            val opName = cursor.get[String]("operationName").toOption.filter(_.nonEmpty)
            if variables.exists(!_.isObject) then Left("'variables' must be an object")
            else Right(GraphQLRequest(q, variables, opName))
