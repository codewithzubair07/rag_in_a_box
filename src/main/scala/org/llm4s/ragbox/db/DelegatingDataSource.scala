package org.llm4s.ragbox.db

import java.io.PrintWriter
import java.sql.Connection
import java.util.logging.Logger
import javax.sql.DataSource

/** `underlying`, for subclasses that hand out its connections differently. */
private[db] class DelegatingDataSource(underlying: DataSource) extends DataSource {
  override def getConnection(): Connection = underlying.getConnection()
  override def getConnection(username: String, password: String): Connection =
    underlying.getConnection(username, password)
  override def getLogWriter: PrintWriter = underlying.getLogWriter
  override def setLogWriter(out: PrintWriter): Unit = underlying.setLogWriter(out)
  override def setLoginTimeout(seconds: Int): Unit = underlying.setLoginTimeout(seconds)
  override def getLoginTimeout: Int = underlying.getLoginTimeout
  override def getParentLogger: Logger = underlying.getParentLogger
  override def unwrap[T](iface: Class[T]): T = underlying.unwrap(iface)
  override def isWrapperFor(iface: Class[?]): Boolean = underlying.isWrapperFor(iface)
}
