#!/usr/bin/env python3
"""The response checks of research R9 for one request (spec 037 S6).

`judge(case, reply, elapsed, validator, timeout)` returns the failures it finds as `(class, detail)` pairs, classes
from report.FAILURE_CLASSES:

- `hang`: no answer within the timeout.
- `error_shape`: an answer that is not JSON-RPC 2.0. That covers a non-JSON body where JSON was due, a 5xx, a wrong
  `jsonrpc` or `id`, both or neither of `result` and `error`, a non-integer `error.code`, a batch answered with the
  wrong count, or a reply to a notification.
- `schema`: a `result`, for a request sent unmutated, that does not match the method's result schema.

A connection the node closed without answering is reported as `crash` by the caller only if the node is then dead;
here it is `error_shape`, except for the bodies a server may refuse at the HTTP layer (`refusable`).
"""

from __future__ import annotations

from typing import Any

# Bodies that are not a JSON-RPC request at all, or too large: a 4xx without a JSON-RPC body is a fair answer.
HTTP_REFUSABLE = frozenset({"truncated", "not_json", "empty_body", "deep_nesting", "oversize_body", "trailing_garbage",
                            "bom", "id_huge", "method_huge", "huge_string", "huge_array", "too_many_params",
                            "object_huge_fields", "unicode"})  # unicode: a lone surrogate is invalid UTF-8
PARSE_ERROR_IDS = (None,)
# The node's HTTP entity limit (pekko-http's default; the JSON-RPC server keeps it). A body past it is refused at the
# HTTP layer whatever it holds, a batch included, and a client still writing it may see the connection closed.
ENTITY_LIMIT = 8 * 1024 * 1024

# The most requests a batch may have on the public port, go-ethereum's default (B-1002). A batch past the port's limit is
# refused whole, with one -32600 in an array; the Engine API's limit is 2,000, and generate.BATCH_SIZES has no size
# between the two.
BATCH_LIMIT = 1000
INVALID_REQUEST = -32600


def refusable(case) -> bool:
    """A body the server may refuse at the HTTP layer: not a JSON-RPC request at all, or past the entity limit."""
    return case.mutation in HTTP_REFUSABLE or len(case.body) > ENTITY_LIMIT


def judge(case, reply, elapsed: float, validator=None, timeout: float = 10.0) -> list[tuple[str, str]]:
    if elapsed > timeout or reply.error == "timeout":
        return [("hang", f"{elapsed:.1f}s")]
    status = reply.status
    if status is not None and status >= 500:
        return [("error_shape", f"HTTP {status}")]
    if case.notification:
        if reply.body is None or reply.body == "" or (isinstance(reply.body, list) and not reply.body):
            return []
        return [("error_shape", "answered a notification")]
    if reply.body is None:
        if refusable(case) and (status is None or status == 101 or 400 <= status < 500):
            return []  # refused before JSON-RPC: a 4xx, a WebSocket close, or a closed connection
        return [("error_shape", reply.error or f"HTTP {status} without a JSON body")]
    if case.batch or case.mutation == "empty_batch":
        return _batch(case, reply.body)
    if not isinstance(reply.body, dict):
        return [("error_shape", f"answer is a {type(reply.body).__name__}")]
    out = _single(reply.body, expected_id(case))
    if not out and case.valid and validator is not None and "result" in reply.body and not _waived(case):
        errors = sorted(validator.iter_errors(reply.body["result"]), key=lambda e: len(list(e.absolute_path)))
        if errors:
            e = errors[0]
            where = "/".join(str(p) for p in e.absolute_path) or "result"
            out.append(("schema", f"{where}: {e.validator} {str(e.message)[:160]}"))
    return out


def _waived(case) -> bool:
    """Requests whose result the pinned schema cannot describe, though clients agree on it: a pending block has null
    `hash`, `nonce` and `miner`; `eth_feeHistory` over 0 blocks has no `baseFeePerGas` and a null `gasUsedRatio`."""
    if b'"pending"' in case.body:
        return True
    return case.method == "eth_feeHistory" and b'"params":["0x0"' in case.body


def expected_id(case) -> Any:
    """The id the answer must echo, or `...` when the request has none a server could read."""
    if case.mutation in ("id_object", "id_float", "id_huge", "id_long_string", "id_null", "truncated", "not_json",
                         "empty_body", "deep_nesting", "oversize_body", "trailing_garbage", "bom", "params_scalar",
                         "method_number", "method_null", "no_jsonrpc", "jsonrpc_1"):
        return ...
    return 1


def _single(body: dict[str, Any], rid: Any) -> list[tuple[str, str]]:
    if body.get("jsonrpc") != "2.0":
        return [("error_shape", f"jsonrpc = {body.get('jsonrpc')!r}")]
    if "id" not in body:
        return [("error_shape", "no id")]
    if rid is not ... and body["id"] != rid:
        return [("error_shape", f"id {str(body['id'])[:40]!r} for request id {rid!r}")]
    has_result, has_error = "result" in body, "error" in body
    if has_result == has_error:
        return [("error_shape", "both result and error" if has_result else "neither result nor error")]
    if has_error:
        err = body["error"]
        if not isinstance(err, dict):
            return [("error_shape", "error is not an object")]
        if not isinstance(err.get("code"), int) or isinstance(err.get("code"), bool):
            return [("error_shape", f"error.code = {str(err.get('code'))[:40]!r}")]
        if not isinstance(err.get("message"), str):
            return [("error_shape", "error.message is not a string")]
    return []


def _batch(case, body: Any) -> list[tuple[str, str]]:
    if case.mutation == "empty_batch":
        # JSON-RPC 2.0 section 6: an empty array is an invalid request, answered with one error object.
        if isinstance(body, dict) and "error" in body:
            return _single(body, ...)
        return [("error_shape", f"empty batch answered with {type(body).__name__} {str(body)[:40]}")]
    if not isinstance(body, list):
        if isinstance(body, dict) and "error" in body:
            return _single(body, ...)  # a server may refuse a batch whole, with one error
        return [("error_shape", f"batch answered with a {type(body).__name__}")]
    if case.batch > BATCH_LIMIT and len(body) == 1 and isinstance(body[0], dict):
        problems = _single(body[0], ...)
        if problems:
            return problems
        if body[0].get("error", {}).get("code") == INVALID_REQUEST:
            return []
    if case.mutation == "batch" and len(body) != case.batch:
        return [("error_shape", f"{len(body)} answers to a batch of {case.batch}")]
    for item in body:
        if not isinstance(item, dict):
            return [("error_shape", "batch item is not an object")]
        problems = _single(item, ...)
        if problems:
            return problems
    return []
