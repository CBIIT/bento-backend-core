# CTDC-2309: Pagination beyond 10,000 records

This change note documents the CTDC-2309 implementation in Bento Backend Core, based on CTDC-1.1.0. It also describes the backend capability needed by the related CTDC-2310 CSV export fix. Its scope is this pagination change and its maintenance decisions.

Implementation reviewed: December 8, 2026. The behavior described here reflects the local implementation; this document does not establish that a particular environment has deployed it.

- [CTDC-2309: Pagination repeats previous page records after the first 10,000 rows](https://tracker.nci.nih.gov/browse/CTDC-2309)
- [CTDC-2310: CSV export contains only the first 10,000 records](https://tracker.nci.nih.gov/browse/CTDC-2310)

## 1. Problem before the fix

The reported UI symptom was that rows 9,901–10,000 displayed correctly, but advancing to rows 10,001–10,100 left the previous records visible. CSV exports also stopped at 10,000 records despite a larger matching count.

Two restrictions existed in the affected core path:

1. `FilterParam.getSize()` reduced a requested `first` to at most 10,000 using `Math.min(...)`. A request for 32,000 records therefore became a search for 10,000.
2. `ESService.elasticMultiSend()` sent every search through `msearch`, with no fallback for a range beyond the search window. With the normal 10,000 index window, `from: 10000, size: 100` exceeds that window.

OpenSearch limits ordinary `from + size` searches through `index.max_result_window`, whose documented default is 10,000. The repeated UI records are the reported symptom, not a promise that OpenSearch returns an earlier page for an invalid range. [OpenSearch pagination documentation](https://docs.opensearch.org/latest/search-plugins/searching-data/paginate/).

## 2. Implemented approach and coverage

Keep the existing 10,000-record search window and use a scroll when a request extends beyond it. Accept up to 200,000 requested records per search through the updated path.

The affected path is `ESService.elasticMultiSend()` and its callers, including YAML-generated searches. The existing `MultipleRequests` wrapper still carries a query name, an OpenSearch `SearchRequest`, and a result mapper. Its structure and the API's `offset`/`first` arguments are unchanged.

The older `collectPage()` helpers retain their existing behavior, including rejection of a requested page size above 10,000. Other query builders and endpoints must be checked individually before claiming that all core APIs support the larger response size. Aggregation bucket limits are unchanged.

```text
API arguments: offset, first, filters, sorting
                    |
                    v
Build SearchRequest; validate pagination arguments
                    |
                    v
ESService.elasticMultiSend()
                    |
          requested size > 200,000?
             /                 \
           yes                  no
            |                    |
        Exception       size > 0 AND offset + size > 10,000?
                            /                     \
                           no                     yes
                            |                      |
                    Existing msearch       Start a new scroll
                    with from/size         from 0, size 10,000
                            |                      |
                            |             Skip records before offset;
                            |             collect requested records;
                            |             fetch more batches as needed
                            |                      |
                            |             Attempt scroll cleanup
                            |                      |
                            +----------+-----------+
                                       |
                              Existing result mapper
                                       |
                                   API result
```

Within one `elasticMultiSend()` call, ordinary searches are grouped in `msearch`. Deep searches run individually and sequentially. This sequencing does not prevent separate API requests from running concurrently.

### Scroll execution

`searchPageWithScroll()`:

1. Copies the original request and search body, retaining filters, sorting, and selected fields.
2. Starts at `from: 0` with `size: 10000`, exact total-hit tracking, a one-minute scroll keep-alive, and partial search results disabled.
3. Counts encountered hits. It skips hits before the requested offset and appends selected hits to the result list.
4. Uses the latest returned scroll ID to fetch subsequent batches until the requested size is collected or an empty batch marks the end.
5. Builds a `SearchResponse` containing the selected hits and initial-response metadata for the existing mapper. The accumulated `took` is OpenSearch-reported processing time, not end-to-end API duration.
6. Attempts to clear the latest scroll ID in `finally`, including after a failure.

A scroll belongs to one search execution inside one API request. Its ID is not returned as a client cursor or reused by the next UI page. The one-minute setting is refreshed on continuation requests; it is not an overall download deadline. Aggregations, when requested, are preserved from the first response. [OpenSearch scroll documentation](https://docs.opensearch.org/latest/api-reference/search-apis/scroll/).

## 3. Limits and API contract

| API argument | Meaning | OpenSearch equivalent for ordinary searches |
| --- | --- | --- |
| `offset` | How many matching records to skip | `from` |
| `first` | How many records to return | `size` |

For scroll requests, the backend starts at `from: 0`, retrieves batches of 10,000, and applies the requested `offset` and `first` while collecting results.

**Provisional limit:** The 200,000-record maximum is pending capacity validation. See the validation note in [section 7](#7-verification).

| Setting or input | Behavior in the updated path |
| --- | --- |
| `Const.ES_UNITS.MAX_SIZE` | Remains 10,000; used as the ordinary-search threshold and scroll batch size. |
| `Const.ES_UNITS.MAX_PAGE_SIZE` | 200,000; provisional maximum requested `first` per search, pending capacity validation. |
| `SCROLL_KEEP_ALIVE` | `1m`; supplied when starting and continuing a scroll. |
| `first: 0` | Uses ordinary `msearch` with positive offsets reset to `from: 0` on a copy, avoiding result-window errors. Filters and aggregations are preserved; the original request is unchanged. No document hits are requested. |
| `first > 200000` | Rejected; the request is not reduced to 200,000. |
| Negative `first` or `offset` | Rejected by `FilterParam`. |
| Fewer matches than the requested size | Return available hits; a short final page is valid. |
| Offset beyond all matches | Return an empty hit list after reaching the end. |
| Missing arguments | Preserve existing defaults; `ESService` interprets an unset search size as 10 and an unset offset as 0. GraphQL schemas can supply their own defaults. |
| `AGGS_SIZE` | Remains 1,000; unrelated to the number of returned file records. |

Reject `first > 200000` explicitly to prevent callers from mistaking a silently truncated response for a complete export. Returning fewer records because the matching dataset has ended remains valid.

The 200,000 cap applies to `first`, not to the maximum offset or matching dataset size. It also does not cap the combined output of several searches in one API operation. A very large offset can therefore cause substantial traversal even with a small `first`.

These values are implementation constants. This change does not add runtime configuration for them or update OpenSearch index settings. The 10,000 threshold assumes the affected indexes permit that window; it is not dynamically discovered from the cluster.

## 4. Worked examples: OpenSearch versus API output

The table assumes exactly 200,000 matching records, unchanged data, and 100 rows per UI page. Offsets are zero-based; displayed row numbers are one-based. Hit counts describe documents transferred from OpenSearch to the backend, not all internal shard work.

| UI page | API offset | API first | Execution | Hits transferred to backend | Records returned to UI |
| --- | ---: | ---: | --- | ---: | ---: |
| 1 | 0 | 100 | Ordinary search | 100 | 100 |
| 2 | 100 | 100 | Ordinary search | 100 | 100 |
| 100 | 9,900 | 100 | Ordinary search | 100 | 100 |
| 101 | 10,000 | 100 | Two scroll batches | 20,000 | 100 |
| 102 | 10,100 | 100 | A new scroll; two batches again | 20,000 | 100 |
| 2,000 | 199,900 | 100 | A new scroll; twenty batches | 200,000 | 100 |

For pages 1–100, each request uses its own `from`/`size` search. The backend receives the requested 100 hits, not all preceding hits. OpenSearch still performs search, sorting, and shard coordination; work can grow with the offset even within this window. [OpenSearch pagination documentation](https://docs.opensearch.org/latest/search-plugins/searching-data/paginate/).

For page 101, the backend skips the first 10,000-hit batch and selects 100 hits from the next batch. Page 102 starts a fresh scroll and repeats traversal. Those two UI requests transfer 40,000 hits to the backend to return 200 records to the UI. There is no cross-request cursor reuse in this implementation.

For a request crossing the boundary, such as `offset: 9950, first: 200`, the backend selects 50 hits from the first batch and 150 from the next.

### Large export through one API request

With exactly 32,000 matches, `offset: 0, first: 32000` produces:

| OpenSearch data fetch | Hits returned | Hits accumulated for the API response |
| --- | ---: | ---: |
| Initial search | 10,000 | 10,000 |
| First continuation | 10,000 | 20,000 |
| Second continuation | 10,000 | 30,000 |
| Third continuation | 2,000 | 32,000 |

The backend then attempts cleanup and returns one combined result. With at least 200,000 matches, `offset: 0, first: 200000` needs twenty nonempty data fetches plus cleanup. If the requested size exceeds the actual matching count, an additional empty fetch may be needed to detect the end.

### Large offset with a small requested page

Assume the same filters match 1,000,000 records and the data remains unchanged. These API arguments are allowed by the current pagination validation:

```json
{
  "offset": 500000,
  "first": 100
}
```

The request asks the backend to skip 500,000 matching records and return rows 500,001–500,100. The 200,000 cap is checked against `first: 100`; it does not reject `offset: 500000` or restrict the dataset to 200,000 records.

| Step | OpenSearch sends to backend | Backend action |
| --- | ---: | --- |
| First 50 batches | 500,000 hits | Skip all these hits. |
| Batch 51 | 10,000 hits | Select its first 100 hits. |
| API response | — | Return 100 records to the caller. |

In this example, **510,000 hits are transferred from OpenSearch to the backend to return 100 records**. These are cumulative transfers across batches, not 510,000 hits retained together in the result list. The backend also retains response buffers as described in section 8. Repeating this API request starts another scroll from the beginning.

### Multiple searches within one GraphQL operation

A client can use GraphQL aliases to request two pages in one operation:

```graphql
{
  batchA: fileOverview(offset: 0, first: 200000) {
    data_file_uuid
  }

  batchB: fileOverview(offset: 200000, first: 200000) {
    data_file_uuid
  }
}
```

`batchA` and `batchB` are labels for two separately resolved searches. Each asks for 200,000 records, so each passes the current `first` limit. Assume at least 400,000 matching records, unchanged data, and stable sorting:

| Search | Hits transferred to backend | Records in its API result |
| --- | ---: | ---: |
| `batchA` | 200,000 | 200,000 |
| `batchB` | 400,000: skip 200,000, then collect 200,000 | 200,000 |
| Combined operation | 600,000 | 400,000 |

The second search starts its own scroll; it does not reuse the first search's position. The API response can therefore contain **400,000 records even though each search has a 200,000-record cap**. This cap does not sum the requested sizes across GraphQL fields or aliases.

Both examples describe work implied by the implementation, not measured load-test results. Controlling total resource use also requires separate decisions about work per operation, traversal or execution-time budgets, and concurrent requests. The `first` cap alone does not provide these controls; evaluating them requires a separate capacity and load-testing investigation.

## 5. Changed files and their responsibilities

Paths below are relative to this document in the core repository.

| File | Change and reason |
| --- | --- |
| [Const.java](../constants/Const.java) | Adds the 200,000 application response limit while retaining the existing 10,000 constant and aggregation sizes. |
| [FilterParam.java](../model/search/filter/FilterParam.java) | Removes the silent 10,000 clamp. Rejects negative pagination inputs and `first` above the application cap. |
| [PaginationFilter.java](../model/search/filter/PaginationFilter.java) | Appends a configured secondary sort field when it is nonblank and differs from the primary field. |
| [YamlQueryFactory.java](../model/search/yaml/YamlQueryFactory.java) | Passes `secondSortField` into the pagination builder. |
| [ESService.java](../service/ESService.java) | Separates ordinary and deep searches; collects requested hits through scroll; rebuilds mapper-compatible responses; checks failures and incomplete responses; attempts cleanup. Adds a constructor for supplying test clients and marks the production constructor for Spring injection. |

`MultipleRequests` and existing mapper interfaces are reused. On the CTDC-1.1.0 base, the configuration model already contains `secondSortField`; this fix connects it to the pagination path.

### Secondary sorting

The consuming backend supplies query-specific YAML, for example:

```yaml
filter:
  type: pagination
  defaultSortField: data_file_name
  secondSortField: data_file_uuid
```

Choose a sortable secondary field whose values uniquely identify documents when the primary field can repeat. The implementation uses the same direction as the primary sort and avoids adding the same field twice. Omitting the setting is supported, but it leaves equal primary values without an explicit unique tie-breaker.

Stable sorting does not freeze data across separate API requests. Each new request can observe index changes. A scroll provides consistency within its own execution; shared snapshot navigation across UI requests is outside this fix. [OpenSearch pagination documentation](https://docs.opensearch.org/latest/search-plugins/searching-data/paginate/).

## 6. Failure behavior

- `FilterParam` throws `IllegalArgumentException` for invalid pagination arguments. The service also rejects a size above 200,000 with `IOException` before sending searches.
- Individual `msearch` failures are checked before mapping their responses.
- Response validation rejects missing responses, timeouts, failed shards, and reported early termination. These checks also apply to ordinary searches on this path.
- A deep search fails if it needs another batch but has no scroll ID.
- Search errors retain their original cause when wrapped by the service. Collected hits are not returned as a successful partial export after a detected search failure.
- Cleanup exceptions are logged without replacing the original result or failure. The context is otherwise left to expire.

These are Java service behaviors. The surrounding GraphQL layer determines the error envelope and null propagation; this change does not define a new HTTP status contract or frontend error message. Other GraphQL fields can have their own execution outcomes.

## 7. Verification

Run the pagination test from the CTDC backend checkout containing `ESServicePaginationTest`:

```sh
mvn -Dtest=ESServicePaginationTest test
```

Earlier local end-to-end checks (November 18, 2026), with the related frontend fix, exported all **57,487 Data Files records** and confirmed UI pagination beyond **10,000 rows** without repeated pages.

The 200,000-record cap remains provisional until a reproducible load-test
report demonstrates acceptable performance in an environment representative
of production.

## 8. Resource usage and future improvements

The backend accumulates the requested hits and retains the first response and current batch. Total memory also includes mapped objects and serialized output, so a 200,000-record response can require substantial memory despite the 10,000-record batch size.

| Consideration | Current behavior | Separate improvement if needed |
| --- | --- | --- |
| Repeated deep-page navigation | Starts again from offset zero for every request. | Introduce a cursor API using PIT plus `search_after`, with frontend cursor history and expiration handling. |
| Large exports | Accumulate results and return one API response. | Add an asynchronous export job with bounded processing and downloadable output. |
| Concurrent requests | Sequential deep searches within one call; independent calls can overlap. | Add request/concurrency controls and resource-based export limits. |
| Long-running requests | Scroll keep-alive is refreshed; there is no new overall deadline. | Define end-to-end time budgets and cancellation behavior. |

Cursor-based navigation is the OpenSearch-recommended direction for frequent user pagination; this change preserves CTDC's existing offset API as a focused fix. [OpenSearch pagination documentation](https://docs.opensearch.org/latest/search-plugins/searching-data/paginate/).
