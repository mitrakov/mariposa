import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.headers.OAuth2BearerToken
import org.apache.pekko.http.scaladsl.server.Directives._
import org.slf4j.LoggerFactory
import spray.json.DefaultJsonProtocol._
import spray.json.{JsValue, JsonParser, RootJsonFormat}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{Connection, DriverManager}
import java.util.concurrent.Executors
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success, Try, Using}

object Main {
  private val logger     = LoggerFactory.getLogger(getClass)
  private val serverPort = sys.props.getOrElse("app.server.port", "7012").toInt
  private val bindHost   = sys.props.getOrElse("app.server.host", "0.0.0.0")
  private val dbUrl      = sys.props.getOrElse("app.sqlite.url", "jdbc:sqlite:file:planet.db?mode=ro")
  private val apiToken   = sys.env.getOrElse("MARIPOSA_TOKEN", sys.props.getOrElse("app.api.token", ""))
  private val maxLimit   = 100
  private val executor   = Executors.newFixedThreadPool(16)

  if (apiToken.isEmpty) throw new IllegalStateException("ERROR: MARIPOSA_TOKEN env var (or -Dapp.api.token) must be set")

  given system: ActorSystem[Nothing] = ActorSystem(Behaviors.empty, "Mariposa")
  given ec: ExecutionContext         = ExecutionContext.fromExecutor(executor)
  given stringListFmt:   RootJsonFormat[List[String]]        = listFormat[String]
  given stringMapFmt:    RootJsonFormat[Map[String, String]] = mapFormat[String, String]
  given pageResponseFmt: RootJsonFormat[SqlitePageResponse]  = jsonFormat2(SqlitePageResponse.apply)

  /** Constant-time token comparison to avoid timing attacks */
  private def isValidToken(candidate: String): Boolean =
    MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8), apiToken.getBytes(StandardCharsets.UTF_8))
  

  /** Opens a read-only SQLite connection */
  private def openConnection(): Connection = {
    val conn = DriverManager.getConnection(dbUrl)
    Using.resource(conn.createStatement()) { _.execute("PRAGMA busy_timeout = 5000;")}
    conn
  }

  /** Lists all user tables in the SQLite database */
  private def listTables(): List[String] = {
    Using.resource(openConnection()) { conn =>
      val sql = "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
      Using.resource(conn.prepareStatement(sql)) { stmt =>
        Using.resource(stmt.executeQuery()) { rs =>
          val tables = ListBuffer[String]()
          while (rs.next()) {
            tables += rs.getString("name")
          }
          tables.toList
        }
      }
    }
  }

  /** Fetches paginated JSON payloads using keyset pagination on `id` */
  private def fetchTablePage(tableName: String, startRow: Option[String], limit: Int): SqlitePageResponse = {
    require(limit >= 1 && limit <= maxLimit, s"'limit' must be between 1 and $maxLimit")
    val validTables = listTables().toSet
    require(validTables.contains(tableName), s"Table '$tableName' does not exist")

    val safeTable = tableName.replace("\"", "\"\"")
    Using.resource(openConnection()) { conn =>
      val sql = startRow match {
        case Some(_) => s"""SELECT id, payload FROM "$safeTable" WHERE id > ? ORDER BY id ASC LIMIT ?"""
        case None    => s"""SELECT id, payload FROM "$safeTable" ORDER BY id ASC LIMIT ?"""
      }

      Using.resource(conn.prepareStatement(sql)) { stmt =>
        startRow match {
          case Some(cursor) =>
            stmt.setString(1, cursor)
            stmt.setInt(2, limit)
          case None =>
            stmt.setInt(1, limit)
        }

        Using.resource(stmt.executeQuery()) { rs =>
          val payloads = ListBuffer[JsValue]()
          var lastId: Option[String] = None

          while (rs.next()) {
            lastId = Some(rs.getString("id"))
            val rawJson = rs.getString("payload")
            payloads += JsonParser(rawJson)
          }

          SqlitePageResponse(payloads.toList, if (payloads.size == limit) lastId else None)
        }
      }
    }
  }

  private val routes = {
    extractCredentials {
      case Some(OAuth2BearerToken(token)) if isValidToken(token) =>
        pathPrefix("v1") {
          path("tables") {
            get {
              onComplete(Future(listTables())) {
                case Success(tablesList) =>
                  logger.info(s"Result: ${tablesList.headOption} ... (${tablesList.size} tables)")
                  complete(tablesList)
                case Failure(ex) =>
                  logger.error("Error: /tables", ex)
                  complete(StatusCodes.InternalServerError, Map("error" -> ex.getMessage))
              }
            }
          } ~ path("table" / Segment) { tableName =>
            get {
              parameters("startRow".?, "limit".as[Int].?(10)) { (startRow, limit) =>
                onComplete(Future(fetchTablePage(tableName, startRow, limit))) {
                  case Success(page) =>
                    logger.info(s"Result: $tableName (${page.rows.size} rows, nextId=${page.nextId})")
                    complete(page)
                  case Failure(ex: IllegalArgumentException) =>
                    complete(StatusCodes.BadRequest, Map("error" -> ex.getMessage))
                  case Failure(ex) =>
                    logger.error(s"Error: /table/$tableName", ex)
                    complete(StatusCodes.InternalServerError, Map("error" -> ex.getMessage))
                }
              }
            }
          }
        }
      case _ => complete(StatusCodes.Unauthorized, Map("error" -> "Unauthorized"))
    }
  }

  @main def runServer(): Unit = {
    val server = Http().newServerAt(bindHost, serverPort).bind(routes)
    server.onComplete {
      case Success(b) => logger.info(s"Mariposa Web (SQLite) is ONLINE at http://$bindHost:${b.localAddress.getPort}/")
      case Failure(e) => logger.error("Failed to start server", e); cleanUp(server)
    }

    sys.addShutdownHook {
      cleanUp(server)
    }
  }

  private def cleanUp(serverFuture: Future[Http.ServerBinding]): Unit = {
    logger.info("Graceful shutdown...")
    val shutdownFuture = for {
      srv <- serverFuture
      _   <- srv.unbind().recover { case _ => () }
      _   <- srv.terminate(1.second)
    } yield {
      system.terminate()
      executor.shutdown()
      logger.info("Good bye! \uD83E\uDD8B")
    }

    Try(Await.result(shutdownFuture, 2.seconds))
  }
}

case class SqlitePageResponse(rows: List[JsValue], nextId: Option[String])
