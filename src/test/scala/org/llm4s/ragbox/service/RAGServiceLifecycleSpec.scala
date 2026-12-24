package org.llm4s.ragbox.service

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.ragbox.testkit.{InMemoryChunkStore, InMemoryDocumentRegistry, StubSearchIndex, TestFixtures}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicBoolean

class RAGServiceLifecycleSpec extends AnyFlatSpec with Matchers {

  "RAGService.close" should "close the document lock" in {
    val closed = new AtomicBoolean(false)
    val lock = new DocumentLock {
      def withLock[A](documentId: String)(work: IO[A]): IO[A] = work
      def tryLock[A](documentId: String)(work: IO[A]): IO[Option[A]] = work.map(Some(_))
      def withAllLocked[A](work: IO[A]): IO[A] = work
      override def close(): IO[Unit] = IO(closed.set(true))
    }
    val service = new RAGService(
      TestFixtures.testAppConfig, new InMemoryDocumentRegistry, new InMemoryChunkStore, (_, _) => new StubSearchIndex, documentLock = lock
    )

    service.close().unsafeRunSync()

    closed.get() shouldBe true
  }

  it should "stop the RAG instance from being built afterwards" in {
    val service = new RAGService(TestFixtures.testAppConfig, new InMemoryDocumentRegistry, new InMemoryChunkStore, (_, _) => new StubSearchIndex)
    service.close().unsafeRunSync()

    service.rag.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("RAG service is closed")
  }
}
