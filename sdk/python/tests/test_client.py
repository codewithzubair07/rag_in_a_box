"""Tests for the RAG in a Box client, with the HTTP API mocked by ``responses``.

The mocked bodies follow the server's JSON (ragbox-core/src/main/scala/org/llm4s/ragbox/model/ApiModels.scala).
"""

from datetime import datetime, timedelta, timezone

import pytest
import requests
import responses
from responses import matchers

from ragbox import Document, RagBoxClient, RagBoxError
from ragbox.client import _parse_time

BASE = "http://ragbox.test"


@pytest.fixture
def client(monkeypatch):
    monkeypatch.delenv("RAGBOX_API_KEY", raising=False)
    return RagBoxClient(BASE)


# ---------------------------------------------------------------- authentication


@responses.activate
def test_api_key_is_sent_as_bearer_token(monkeypatch):
    monkeypatch.delenv("RAGBOX_API_KEY", raising=False)
    responses.get(
        f"{BASE}/api/v1/stats",
        json={"documentCount": 0},
        match=[matchers.header_matcher({"Authorization": "Bearer rat_abc"})],
    )
    RagBoxClient(BASE, api_key="rat_abc").stats()


@responses.activate
def test_api_key_falls_back_to_environment(monkeypatch):
    monkeypatch.setenv("RAGBOX_API_KEY", "from-env")
    responses.get(
        f"{BASE}/api/v1/stats",
        json={},
        match=[matchers.header_matcher({"Authorization": "Bearer from-env"})],
    )
    RagBoxClient(BASE).stats()


@responses.activate
def test_no_credential_sends_no_authorization_header(client):
    responses.get(f"{BASE}/health", json={"status": "healthy"})
    client.health()
    assert "Authorization" not in responses.calls[0].request.headers


@responses.activate
def test_error_response_is_raised_with_its_fields(client):
    responses.get(
        f"{BASE}/api/v1/stats",
        status=401,
        json={"error": "unauthorized", "message": "Authentication required"},
    )
    with pytest.raises(RagBoxError) as info:
        client.stats()
    assert info.value.status_code == 401
    assert info.value.error == "unauthorized"
    assert info.value.message == "Authentication required"
    assert isinstance(info.value, requests.HTTPError)


# ---------------------------------------------------------------- documents


@responses.activate
def test_upload_posts_json(client):
    responses.post(
        f"{BASE}/api/v1/documents",
        status=201,
        json={"documentId": "d1", "chunks": 3, "message": "ok"},
        match=[matchers.json_params_matcher({
            "content": "hello", "filename": "a.txt", "collection": "docs", "readableBy": ["alice"],
        })],
    )
    result = client.upload("hello", filename="a.txt", collection="docs", readable_by=["alice"])
    assert result["documentId"] == "d1"


@responses.activate
def test_upload_file_sends_multipart(client, tmp_path):
    path = tmp_path / "guide.md"
    path.write_bytes(b"# Guide")
    responses.post(f"{BASE}/api/v1/documents/upload", status=201,
                   json={"documentId": "d2", "chunks": 1, "message": "ok"})

    result = client.upload_file(path, collection="docs", metadata={"team": "a"}, readable_by=["alice", "bob"])

    assert result["documentId"] == "d2"
    request = responses.calls[0].request
    assert request.headers["Content-Type"].startswith("multipart/form-data")
    body = request.body
    assert b'name="file"; filename="guide.md"' in body
    assert b"# Guide" in body
    assert b'name="collection"' in body and b"docs" in body
    assert b'{"team": "a"}' in body
    assert b"alice,bob" in body


@responses.activate
def test_upsert_sends_hash_and_skips_unchanged(client):
    doc = Document(id="doc/1", content="text", metadata={"k": "v"}, collection="docs")
    responses.put(
        f"{BASE}/api/v1/documents/doc%2F1",
        status=201,
        json={"documentId": "doc/1", "chunks": 2, "action": "created", "message": "ok"},
        match=[matchers.json_params_matcher({
            "content": "text", "contentHash": doc.content_hash(), "metadata": {"k": "v"}, "collection": "docs",
        })],
    )
    assert client.upsert(doc).action == "created"
    # Second call is answered from the local cache
    assert client.upsert(doc).action == "unchanged"
    assert len(responses.calls) == 1


@responses.activate
def test_a_document_that_is_only_stored_is_no_error_and_can_be_sent_again(client):
    doc = Document(id="d", content="text")
    body = {"documentId": "d", "chunks": 0, "action": "created", "message": "Stored", "indexed": False}
    responses.put(f"{BASE}/api/v1/documents/d", status=202, json=body)
    responses.put(f"{BASE}/api/v1/documents/d", status=200, json={**body, "chunks": 1, "action": "unchanged", "indexed": True})
    assert [client.upsert(doc).indexed for _ in range(3)] == [False, True, True]
    assert len(responses.calls) == 2


@responses.activate
def test_index_later_is_sent_only_if_asked_for(client):
    stored = {"documentId": "d", "chunks": 0, "action": "created", "message": "Stored", "indexed": False}
    responses.post(f"{BASE}/api/v1/documents", status=202, json=stored)
    responses.post(f"{BASE}/api/v1/documents/upload", status=202, json=stored)
    responses.put(f"{BASE}/api/v1/documents/d", status=202, json=stored)
    doc = Document(id="d", content="x")
    for options in ({}, {"index_later": True}):
        assert client.upload("x", **options)["indexed"] is False
        assert client.upload_file(b"x", filename="x.txt", **options)["indexed"] is False
        assert client.upsert(doc, **options).indexed is False
        assert [r.indexed for r in client.upsert_batch([doc], **options)] == [False]
    assert [call.request.params for call in responses.calls] == [{}] * 4 + [{"indexLater": "true"}] * 4


@responses.activate
def test_wait_until_indexed_asks_until_it_is(client):
    url = f"{BASE}/api/v1/documents/a%2Fb"
    responses.get(url, json={"id": "a/b", "indexed": False})
    responses.get(url, json={"id": "a/b", "indexed": False})
    responses.get(url, json={"id": "a/b", "indexed": True})
    assert client.wait_until_indexed("a/b", poll_interval=0)["indexed"] is True
    assert len(responses.calls) == 3


@responses.activate
def test_wait_until_indexed_gives_up(client):
    responses.get(f"{BASE}/api/v1/documents/d", json={"id": "d", "indexed": False})
    with pytest.raises(TimeoutError):
        client.wait_until_indexed("d", timeout=0.05, poll_interval=0.01)
    responses.get(f"{BASE}/api/v1/documents/gone", status=404, json={"error": "not_found", "message": "gone"})
    with pytest.raises(RagBoxError) as info:
        client.wait_until_indexed("gone")
    assert info.value.status_code == 404


@responses.activate
def test_list_documents_passes_paging_and_filters(client):
    responses.get(
        f"{BASE}/api/v1/documents",
        json={"documents": [], "total": 0, "page": 2, "pageSize": 10, "hasMore": False},
        match=[matchers.query_param_matcher({"page": "2", "pageSize": "10", "collection": "docs", "search": "x"})],
    )
    assert client.list_documents(page=2, page_size=10, collection="docs", search="x")["page"] == 2


@responses.activate
def test_iter_documents_follows_pages(client):
    responses.get(f"{BASE}/api/v1/documents", json={"documents": [{"id": "a"}], "hasMore": True},
                  match=[matchers.query_param_matcher({"page": "1", "pageSize": "1"})])
    responses.get(f"{BASE}/api/v1/documents", json={"documents": [{"id": "b"}], "hasMore": False},
                  match=[matchers.query_param_matcher({"page": "2", "pageSize": "1"})])
    assert [d["id"] for d in client.iter_documents(page_size=1)] == ["a", "b"]


@responses.activate
def test_clear_all_uses_explicit_opt_in(client):
    responses.delete(f"{BASE}/api/v1/documents", json={"message": "All documents cleared"},
                     match=[matchers.query_param_matcher({"all": "true"})])
    client.clear_all()


@responses.activate
def test_delete_batch_sends_document_ids(client):
    responses.delete(
        f"{BASE}/api/v1/documents",
        json={"message": "ok", "deletedCount": 2, "dryRun": False},
        match=[matchers.json_params_matcher({"documentIds": ["a", "b"]})],
    )
    assert client.delete_batch(["a", "b"])["deletedCount"] == 2


@responses.activate
def test_collections(client):
    responses.get(f"{BASE}/api/v1/collections", json={"collections": ["default", "docs"]})
    assert client.collections() == ["default", "docs"]


# ---------------------------------------------------------------- query


@responses.activate
def test_query_parses_contexts_and_usage(client):
    responses.post(
        f"{BASE}/api/v1/query",
        json={
            "answer": "42",
            "contexts": [{"content": "c", "score": 0.9, "metadata": {}, "documentId": "d1", "chunkIndex": 0}],
            "usage": {"promptTokens": 10, "completionTokens": 5, "totalTokens": 15},
            "citations": [1],
            "keywordOnly": True,
        },
        match=[matchers.json_params_matcher({"question": "q?", "topK": 3})],
    )
    result = client.query("q?", top_k=3)
    assert result.answer == "42"
    assert result.contexts[0].document_id == "d1"
    assert result.total_tokens == 15
    assert result.citations == [1]
    assert result.keyword_only is True


@responses.activate
def test_query_sends_include_metadata_and_similarity_threshold(client):
    responses.post(
        f"{BASE}/api/v1/query",
        json={"answer": "a", "contexts": []},
        match=[matchers.json_params_matcher({
            "question": "q?", "includeMetadata": False, "overrides": {"similarityThreshold": 0.6}
        })],
    )
    result = client.query("q?", include_metadata=False, similarity_threshold=0.6)
    assert result.answer == "a"
    assert result.keyword_only is False  # a server from before the field


@responses.activate
def test_query_sends_temperature(client):
    responses.post(
        f"{BASE}/api/v1/query",
        json={"answer": "a", "contexts": []},
        match=[matchers.json_params_matcher({
            "question": "q?", "overrides": {"similarityThreshold": 0.6, "llmTemperature": 0.0}
        })],
    )
    assert client.query("q?", similarity_threshold=0.6, temperature=0.0).answer == "a"


@responses.activate
def test_filter_is_sent_on_query_stream_and_search(client):
    metadata = {"lang": ["en"], "team": ["docs", "support"]}
    responses.post(f"{BASE}/api/v1/query", json={"answer": "a", "contexts": []},
                   match=[matchers.json_params_matcher({"question": "q", "topK": 3, "filter": metadata})])
    responses.post(f"{BASE}/api/v1/query/stream", body=b'event: start\ndata: {"queryId":"q1"}\n\n',
                   content_type="text/event-stream",
                   match=[matchers.json_params_matcher({"question": "q", "filter": metadata})])
    responses.post(f"{BASE}/api/v1/search", json={"results": [], "count": 0},
                   match=[matchers.json_params_matcher({"query": "q", "collection": "docs", "filter": metadata})])
    assert client.query("q", top_k=3, filter=metadata).answer == "a"
    assert [e.event for e in client.query_stream("q", filter=metadata)] == ["start"]
    assert client.search("q", collection="docs", filter=metadata).count == 0


@responses.activate
@pytest.mark.parametrize("falsy, sent", [
    ({"top_k": 0}, {"topK": 0}),
    ({"collection": ""}, {"collection": ""}),
    ({"filter": {}}, {"filter": {}}),
    ({"filter": {"lang": []}}, {"filter": {"lang": []}}),
    ({"filter": {"lang": "en"}}, {"filter": {"lang": "en"}}),
])
def test_falsy_or_wrong_arguments_are_left_to_the_server_to_refuse(client, falsy, sent):
    refusal = {"status": 400, "json": {"error": "bad_request", "message": "refused"}}
    for path, question in (("query", "question"), ("query/stream", "question"), ("search", "query")):
        responses.post(f"{BASE}/api/v1/{path}", match=[matchers.json_params_matcher({question: "q", **sent})], **refusal)
    for method in (client.query, client.query_stream, client.search):
        with pytest.raises(RagBoxError) as info:
            method("q", **falsy)
        assert info.value.status_code == 400


@responses.activate
def test_search_parses_results(client):
    responses.post(f"{BASE}/api/v1/search",
                   json={"results": [{"content": "c", "score": 0.5, "metadata": {"a": "b"}}], "count": 1, "keywordOnly": True})
    result = client.search("q")
    assert result.count == 1
    assert result.results[0].metadata == {"a": "b"}
    assert result.keyword_only is True


# ---------------------------------------------------------------- sync


@responses.activate
def test_list_synced_documents_reads_documents_array(client):
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "a", "collection": "docs"}, {"id": "b"}], "total": 2},
    )
    assert client.list_synced_documents() == ["a", "b"]


@responses.activate
def test_synced_documents_follows_pages(client):
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "a"}], "total": 2, "page": 1, "pageSize": 1, "hasMore": True},
        match=[matchers.query_param_matcher({"page": "1"})],
    )
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "b"}], "total": 2, "page": 2, "pageSize": 1, "hasMore": False},
        match=[matchers.query_param_matcher({"page": "2"})],
    )
    assert client.list_synced_documents() == ["a", "b"]


@responses.activate
def test_synced_documents_include_and_since(client):
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "a", "hash": "h", "updatedAt": "2026-01-02T03:04:05Z"}], "total": 1},
        match=[matchers.query_param_matcher({"include": "hash,updatedAt", "since": "2026-01-01T00:00:00Z", "page": "1"})],
    )
    docs = client.synced_documents(include_hash=True, include_updated_at=True, since=datetime(2026, 1, 1))
    assert docs[0].hash == "h"
    assert docs[0].updated_at == datetime(2026, 1, 2, 3, 4, 5, tzinfo=timezone.utc)


@responses.activate
def test_synced_documents_source_filter_and_field(client):
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "c1", "source": "confluence"}, {"id": "u1", "source": None}], "total": 2},
        match=[matchers.query_param_matcher({"source": "confluence", "page": "1"})],
    )
    docs = client.synced_documents(source="confluence")
    assert [(d.id, d.source) for d in docs] == [("c1", "confluence"), ("u1", None)]


@responses.activate
def test_list_synced_documents_passes_source(client):
    responses.get(
        f"{BASE}/api/v1/sync/documents",
        json={"documents": [{"id": "a", "source": "api"}], "total": 1},
        match=[matchers.query_param_matcher({"source": "api", "page": "1"})],
    )
    assert client.list_synced_documents(source="api") == ["a"]


@responses.activate
def test_check_documents(client):
    responses.post(
        f"{BASE}/api/v1/sync/check",
        json={"found": [{"id": "a", "hash": "h"}], "missing": ["b"]},
        match=[matchers.json_params_matcher({"documentIds": ["a", "b"]})],
    )
    result = client.check_documents(["a", "b"])
    assert result["found"][0].id == "a"
    assert result["missing"] == ["b"]


@responses.activate
def test_sync_prunes_and_status(client):
    responses.post(
        f"{BASE}/api/v1/sync",
        json={"message": "Sync completed", "prunedCount": 1, "dryRun": False},
        match=[matchers.json_params_matcher({"keepDocumentIds": ["a"]})],
    )
    responses.get(
        f"{BASE}/api/v1/sync/status",
        json={"lastSyncTime": "2026-01-01T00:00:00Z", "documentCount": 1, "chunkCount": 4},
    )
    assert client.sync(keep_ids=["a"])["prunedCount"] == 1
    status = client.sync_status()
    assert status.document_count == 1
    assert status.last_sync_time == datetime(2026, 1, 1, tzinfo=timezone.utc)


@responses.activate
def test_sync_without_body_marks_complete(client):
    responses.post(f"{BASE}/api/v1/sync", json={"message": "Sync completed", "prunedCount": 0, "dryRun": False})
    client.sync()
    assert responses.calls[0].request.body is None


@responses.activate
def test_sync_dry_run(client):
    responses.post(
        f"{BASE}/api/v1/sync",
        json={"message": "Dry run", "prunedCount": 1, "prunedIds": ["x"], "dryRun": True},
        match=[matchers.json_params_matcher({"keepDocumentIds": ["a"], "dryRun": True})],
    )
    assert client.sync(keep_ids=["a"], dry_run=True)["prunedIds"] == ["x"]


@responses.activate
def test_sync_dry_run_without_keep_ids_sends_nothing(client):
    responses.post(f"{BASE}/api/v1/sync", json={"message": "Sync completed", "prunedCount": 0, "dryRun": False})
    with pytest.raises(ValueError, match="keep_ids"):
        client.sync(dry_run=True)
    assert len(responses.calls) == 0


@responses.activate
def test_sync_max_removals(client):
    responses.put(f"{BASE}/api/v1/documents/x", json={"documentId": "x", "chunks": 1, "action": "created", "message": "ok"})
    client.upsert(Document(id="x", content="text"))
    pushed = dict(client._pushed_docs)
    for limit, answer in (
        (0, {"message": "Sync not completed", "prunedCount": 0, "dryRun": False, "removalsHeldBack": 1, "removalsHeldBackReason": "why"}),
        (1, {"message": "Sync completed", "prunedCount": 1, "dryRun": False, "removalsHeldBack": 0}),
    ):
        responses.post(
            f"{BASE}/api/v1/sync", json=answer, match=[matchers.json_params_matcher({"keepDocumentIds": ["a"], "maxRemovals": limit})]
        )
        assert client.sync(keep_ids=["a"], max_removals=limit) == answer
        # What the server kept is still known as pushed
        assert client._pushed_docs == (pushed if limit == 0 else {})


# ---------------------------------------------------------------- query ids, feedback, sync sources (#54)


@responses.activate
def test_query_returns_query_id_for_feedback(client):
    responses.post(f"{BASE}/api/v1/query", json={"answer": "a", "contexts": [], "queryId": "q-123"})
    responses.post(
        f"{BASE}/api/v1/feedback",
        json={"success": True, "message": "Feedback recorded"},
        match=[matchers.json_params_matcher({"queryId": "q-123", "rating": 5, "comment": "great"})],
    )
    result = client.query("q?")
    assert result.query_id == "q-123"
    assert client.feedback(result.query_id, 5, comment="great")["success"] is True


@responses.activate
def test_feedback_on_someone_elses_query_raises_not_found(client):
    responses.post(
        f"{BASE}/api/v1/feedback",
        status=404,
        json={"error": "not_found", "message": "Query q-1 not found"},
    )
    with pytest.raises(RagBoxError) as err:
        client.feedback("q-1", 3, relevant_chunks=["c1"])
    assert err.value.status_code == 404
    assert responses.calls[0].request.body is not None


@responses.activate
def test_client_source_is_sent_on_upsert_and_sync(monkeypatch):
    monkeypatch.delenv("RAGBOX_API_KEY", raising=False)
    client = RagBoxClient(BASE, source="confluence")
    doc = Document(id="d", content="text")
    responses.put(
        f"{BASE}/api/v1/documents/d",
        status=201,
        json={"documentId": "d", "chunks": 1, "action": "created", "message": "ok"},
        match=[matchers.json_params_matcher({"content": "text", "contentHash": doc.content_hash(), "source": "confluence"})],
    )
    responses.post(
        f"{BASE}/api/v1/sync",
        json={"message": "Sync completed", "prunedCount": 0, "dryRun": False, "scope": "source", "source": "confluence"},
        match=[matchers.json_params_matcher({"keepDocumentIds": ["d"], "source": "confluence"})],
    )
    client.upsert(doc)
    assert client.sync(keep_ids=["d"])["source"] == "confluence"


@responses.activate
def test_an_empty_source_is_sent_and_not_taken_for_another_one(client):
    doc = Document(id="d", content="text")
    refusal = {"status": 400, "json": {"error": "bad_request", "message": "Invalid source ''"}}
    responses.put(
        f"{BASE}/api/v1/documents/d",
        match=[matchers.json_params_matcher({"content": "text", "contentHash": doc.content_hash(), "source": ""})],
        **refusal,
    )
    responses.post(
        f"{BASE}/api/v1/sync", match=[matchers.json_params_matcher({"keepDocumentIds": [], "source": ""})], **refusal
    )
    confluence = RagBoxClient(BASE, source="confluence")
    unnamed = RagBoxClient(BASE, source="")
    for call in (
        lambda: unnamed.upsert(doc), lambda: unnamed.sync(keep_ids=[]), lambda: confluence.sync(keep_ids=[], source=""),
    ):
        with pytest.raises(RagBoxError):
            call()


@responses.activate
def test_sync_scope_all_sends_no_source(monkeypatch):
    monkeypatch.delenv("RAGBOX_API_KEY", raising=False)
    client = RagBoxClient(BASE, source="confluence")
    responses.post(
        f"{BASE}/api/v1/sync",
        json={"message": "Dry run", "prunedCount": 0, "prunedIds": [], "dryRun": True, "scope": "all"},
        match=[matchers.json_params_matcher({"keepDocumentIds": [], "dryRun": True, "scope": "all"})],
    )
    assert client.sync(keep_ids=[], dry_run=True, scope="all")["scope"] == "all"


# ---------------------------------------------------------------- chat sessions

SESSION = {
    "id": "s1", "title": "Hello", "collectionPattern": "docs", "messageCount": 2,
    "createdAt": "2026-01-01T00:00:00Z", "updatedAt": "2026-01-01T00:01:00Z", "isArchived": False,
}


def _message(id, role, content, **extra):
    return {"id": id, "sessionId": "s1", "role": role, "content": content,
            "createdAt": "2026-01-01T00:00:00Z", "messageIndex": 0, **extra}


@responses.activate
def test_create_chat_session(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions",
        status=201,
        json={"session": SESSION, "message": "Session created"},
        match=[matchers.json_params_matcher({"title": "Hello", "collectionPattern": "docs"})],
    )
    session = client.create_chat_session(title="Hello", collection="docs")
    assert session.id == "s1"
    assert session.collection_pattern == "docs"
    assert session.message_count == 2
    assert session.created_at == datetime(2026, 1, 1, tzinfo=timezone.utc)


@responses.activate
def test_list_chat_sessions(client):
    responses.get(
        f"{BASE}/api/v1/chat/sessions",
        json={"sessions": [SESSION], "total": 7},
        match=[matchers.query_param_matcher({"limit": 1, "offset": 2, "includeArchived": "true"})],
    )
    page = client.list_chat_sessions(limit=1, offset=2, include_archived=True)
    assert page.total == 7
    assert [s.id for s in page.sessions] == ["s1"]


@responses.activate
def test_get_chat_session_with_messages(client):
    responses.get(
        f"{BASE}/api/v1/chat/sessions/s1",
        json={"session": SESSION, "messages": [
            _message("m1", "user", "hi"),
            _message("m2", "assistant", "hello", queryLogId="q1", rating=5,
                     citations=[2, 1], contexts=[{"content": "c", "score": 0.9, "metadata": {}},
                                                 {"content": "d", "score": 0.8, "metadata": {}}]),
        ]},
    )
    detail = client.get_chat_session("s1")
    assert detail.session.title == "Hello"
    assert [m.role for m in detail.messages] == ["user", "assistant"]
    assert detail.messages[1].query_id == "q1"
    assert detail.messages[1].rating == 5
    assert detail.messages[1].contexts[0].content == "c"
    assert detail.messages[1].citations == [2, 1]
    assert detail.messages[0].citations is None


@responses.activate
def test_update_and_delete_chat_session(client):
    responses.put(
        f"{BASE}/api/v1/chat/sessions/s%2F1",
        json={**SESSION, "id": "s/1", "isArchived": True},
        match=[matchers.json_params_matcher({"title": "New", "isArchived": True})],
    )
    responses.delete(f"{BASE}/api/v1/chat/sessions/s%2F1", json={"success": True, "message": "Session deleted"})
    session = client.update_chat_session("s/1", title="New", is_archived=True)
    assert session.is_archived is True
    client.delete_chat_session("s/1")


@responses.activate
def test_missing_chat_session_raises(client):
    responses.get(
        f"{BASE}/api/v1/chat/sessions/nope",
        status=404,
        json={"error": "not_found", "message": "Session 'nope' not found"},
    )
    with pytest.raises(RagBoxError) as info:
        client.get_chat_session("nope")
    assert info.value.status_code == 404


@responses.activate
def test_send_message(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions/s1/messages",
        json={"userMessage": _message("m1", "user", "hi"),
              "assistantMessage": _message("m2", "assistant", "hello", queryLogId="q1", citations=[]),
              "keywordOnly": True},
        match=[matchers.json_params_matcher({"content": "hi"})],
    )
    reply = client.send_message("s1", "hi")
    assert reply.user_message.content == "hi"
    assert reply.assistant_message.content == "hello"
    assert reply.assistant_message.query_id == "q1"
    assert reply.assistant_message.citations == []
    assert reply.user_message.citations is None
    assert reply.keyword_only is True
    assert reply.error is None


# The server's timestamps are Java Instants, with up to nine fractional digits; datetime.fromisoformat rejects
# anything but three or six of them before Python 3.11.
_UTC = timezone.utc


@pytest.mark.parametrize("value, expected", [
    ("2026-12-22T03:00:27.123456789Z", datetime(2026, 12, 22, 3, 0, 27, 123456, tzinfo=_UTC)),
    ("2026-12-22T03:00:27.123456Z", datetime(2026, 12, 22, 3, 0, 27, 123456, tzinfo=_UTC)),
    ("2026-12-22T03:00:27.123Z", datetime(2026, 12, 22, 3, 0, 27, 123000, tzinfo=_UTC)),
    ("2026-12-22T03:00:27.5Z", datetime(2026, 12, 22, 3, 0, 27, 500000, tzinfo=_UTC)),
    ("2026-12-22T03:00:27Z", datetime(2026, 12, 22, 3, 0, 27, tzinfo=_UTC)),
    ("2026-12-22T03:00:27.123456789+05:30",
     datetime(2026, 12, 22, 3, 0, 27, 123456, tzinfo=timezone(timedelta(hours=5, minutes=30)))),
])
def test_parse_time_reads_the_servers_instants(value, expected):
    assert _parse_time(value) == expected


def test_parse_time_of_nothing_is_none():
    assert _parse_time(None) is None
    assert _parse_time("") is None


@responses.activate
def test_chat_methods_accept_nanosecond_timestamps(client):
    nanos = "2026-12-22T03:00:27.123456789Z"
    responses.post(
        f"{BASE}/api/v1/chat/sessions",
        status=201,
        json={"session": {**SESSION, "createdAt": nanos, "updatedAt": nanos}, "message": "Session created"},
    )
    responses.post(
        f"{BASE}/api/v1/chat/sessions/s1/messages",
        json={"userMessage": _message("m1", "user", "hi", createdAt=nanos),
              "assistantMessage": _message("m2", "assistant", "hello", createdAt=nanos)},
    )
    expected = datetime(2026, 12, 22, 3, 0, 27, 123456, tzinfo=_UTC)
    session = client.create_chat_session(title="Hello", collection="docs")
    assert session.created_at == expected
    assert session.updated_at == expected
    reply = client.send_message("s1", "hi")
    assert reply.user_message.created_at == expected
    assert reply.assistant_message.created_at == expected


@responses.activate
def test_send_message_reports_a_server_side_answer_failure(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions/s1/messages",
        json={"userMessage": _message("m1", "user", "hi"),
              "assistantMessage": _message("m2", "assistant", "Sorry, I encountered an error: boom"),
              "error": "boom"},
    )
    assert client.send_message("s1", "hi").error == "boom"


@responses.activate
def test_chat_messages_carry_the_servers_token_usage(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions/s1/messages",
        json={"userMessage": _message("m1", "user", "hi", usage=None),
              "assistantMessage": _message("m2", "assistant", "hello",
                                           usage={"promptTokens": 10, "completionTokens": 5, "totalTokens": 15})},
    )
    reply = client.send_message("s1", "hi")
    assert (reply.assistant_message.prompt_tokens, reply.assistant_message.completion_tokens,
            reply.assistant_message.total_tokens) == (10, 5, 15)
    # a user message has no usage: the server sends null, or leaves the key out
    assert reply.user_message.total_tokens is None
    assert _chat_message_without_usage().prompt_tokens is None


def _chat_message_without_usage():
    from ragbox.client import _chat_message
    return _chat_message(_message("m3", "assistant", "hello"))


@responses.activate
def test_rate_message(client):
    responses.put(
        f"{BASE}/api/v1/chat/messages/m2/rate",
        json={"success": True, "message": "Rating saved"},
        match=[matchers.json_params_matcher({"rating": 4})],
    )
    assert client.rate_message("m2", 4)["success"] is True


# ---------------------------------------------------------------- streaming

SSE = (
    'event: start\ndata: {"queryId":"q1","timestamp":"2026-01-01T00:00:00Z"}\n\n'
    'event: context\ndata: {"context":{"content":"c","score":0.9,"metadata":{}},"index":0}\n\n'
    'event: chunk\ndata: {"chunk":"Hel"}\n\n'
    ': keep-alive\n\n'
    'event: chunk\ndata: {"chunk":"lo \\u00e9"}\n\n'
    'event: answer\ndata: {"answer":"Hello \\u00e9"}\n\n'
    'event: complete\ndata: {"queryId":"q1","totalContexts":1}\n\n'
)


@responses.activate
def test_query_stream_yields_typed_events(client):
    responses.post(
        f"{BASE}/api/v1/query/stream",
        body=SSE.encode("utf-8"),
        content_type="text/event-stream",
        match=[matchers.json_params_matcher({"question": "q", "topK": 3, "overrides": {"llmTemperature": 0.2}})],
    )
    events = list(client.query_stream("q", top_k=3, temperature=0.2))
    assert [e.event for e in events] == ["start", "context", "chunk", "chunk", "answer", "complete"]
    assert events[0].data["queryId"] == "q1"
    assert events[1].data["context"]["content"] == "c"
    assert "".join(e.text for e in events if e.event == "chunk") == "Hello é"
    assert events[4].text == "Hello é"
    assert events[5].text is None
    assert responses.calls[0].request.headers["Accept"] == "text/event-stream"


@responses.activate
def test_query_stream_raises_before_streaming_on_an_error_status(client):
    responses.post(
        f"{BASE}/api/v1/query/stream",
        status=400,
        json={"error": "bad_request", "message": "Query too long"},
    )
    with pytest.raises(RagBoxError) as info:
        client.query_stream("q")  # raises on the call itself, not on first iteration
    assert info.value.status_code == 400


@responses.activate
def test_stream_error_event_is_yielded_last(client):
    responses.post(
        f"{BASE}/api/v1/query/stream",
        body=(
            'event: start\ndata: {"queryId":"q1"}\n\n'
            'event: error\ndata: {"error":"query_failed","message":"LLM down"}\n\n'
        ).encode(),
        content_type="text/event-stream",
    )
    events = list(client.query_stream("q"))
    assert events[-1].event == "error"
    assert events[-1].data["message"] == "LLM down"


@responses.activate
def test_stream_handles_crlf_and_a_final_event_without_blank_line(client):
    responses.post(
        f"{BASE}/api/v1/query/stream",
        body=b'event: chunk\r\ndata: {"chunk":"a"}\r\n\r\nevent: answer\r\ndata: {"answer":"a"}',
        content_type="text/event-stream",
    )
    events = list(client.query_stream("q"))
    assert [e.text for e in events] == ["a", "a"]


@responses.activate
def test_send_message_stream(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions/s1/messages/stream",
        body=(
            'event: start\ndata: {"queryId":"q1","userMessageId":"m1"}\n\n'
            'event: chunk\ndata: {"chunk":"Hi"}\n\n'
            'event: complete\ndata: {"queryId":"q1","totalContexts":0}\n\n'
        ).encode(),
        content_type="text/event-stream",
        match=[matchers.json_params_matcher({"content": "hello"})],
    )
    events = list(client.send_message_stream("s1", "hello"))
    assert events[0].data["userMessageId"] == "m1"
    assert events[1].text == "Hi"
    assert events[-1].event == "complete"


@responses.activate
def test_send_message_stream_unknown_session_raises(client):
    responses.post(
        f"{BASE}/api/v1/chat/sessions/nope/messages/stream",
        status=404,
        json={"error": "not_found", "message": "Session 'nope' not found"},
    )
    with pytest.raises(RagBoxError):
        client.send_message_stream("nope", "hi")


# ---------------------------------------------------------------- closing a stream

@pytest.fixture
def closed_responses(monkeypatch):
    """The responses ``requests`` was asked to close, in order."""
    closed = []
    original = requests.Response.close

    def record(self):
        closed.append(self)
        original(self)

    monkeypatch.setattr(requests.Response, "close", record)
    return closed


def _mock_stream():
    responses.post(f"{BASE}/api/v1/query/stream", body=SSE.encode("utf-8"), content_type="text/event-stream")


@responses.activate
def test_closing_a_stream_that_was_never_iterated_closes_its_response(client, closed_responses):
    _mock_stream()
    stream = client.query_stream("q")
    assert closed_responses == []
    stream.close()
    assert len(closed_responses) == 1
    assert list(stream) == []


@responses.activate
def test_a_stream_in_a_with_block_is_closed_when_the_block_ends_early(client, closed_responses):
    _mock_stream()
    with client.query_stream("q") as stream:
        assert next(stream).event == "start"
    assert closed_responses
    assert len({id(r) for r in closed_responses}) == 1
    assert list(stream) == []


@responses.activate
def test_closing_a_stream_twice_or_after_it_ended_is_harmless(client, closed_responses):
    _mock_stream()
    stream = client.query_stream("q")
    assert len(list(stream)) == 6
    assert closed_responses
    stream.close()
    stream.close()


@responses.activate
def test_send_message_stream_can_be_closed_before_it_is_read(client, closed_responses):
    responses.post(f"{BASE}/api/v1/chat/sessions/s1/messages/stream", body=SSE.encode("utf-8"),
                   content_type="text/event-stream")
    stream = client.send_message_stream("s1", "hi")
    stream.close()
    assert len(closed_responses) == 1
