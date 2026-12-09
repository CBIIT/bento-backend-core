package gov.nih.nci.bento.service;

import com.google.gson.*;
import gov.nih.nci.bento.model.ConfigurationDAO;
import gov.nih.nci.bento.constants.Const;
import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.service.connector.AWSClient;
import gov.nih.nci.bento.service.connector.AbstractClient;
import gov.nih.nci.bento.service.connector.DefaultClient;
import org.apache.http.util.EntityUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.opensearch.OpenSearchException;
import org.opensearch.action.search.*;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.profile.SearchProfileShardResults;
import org.springframework.beans.factory.annotation.Autowired;
import org.opensearch.client.*;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.*;

@Service("ESService")
public class ESService {
    public static final String SCROLL_ENDPOINT = "/_search/scroll";
    public static final String JSON_OBJECT = "jsonObject";
    public static final String AGGS = "aggs";
    public static final int MAX_ES_SIZE = Const.ES_UNITS.MAX_SIZE;
    private static final String SCROLL_KEEP_ALIVE = "1m";

    private static final Logger logger = LogManager.getLogger(RedisService.class);
    private RestClient client;
    private final RestHighLevelClient restHighLevelClient;
    private final Gson gson;

    @Autowired
    public ESService(ConfigurationDAO config){
        this.gson = new GsonBuilder().serializeNulls().create();
        logger.info("Initializing Elasticsearch client");
        // Base on host name to use signed request (AWS) or not (local)
        AbstractClient abstractClient = config.isEsSignRequests() ? new AWSClient(config) : new DefaultClient(config);
        restHighLevelClient = abstractClient.getElasticClient();
        client = abstractClient.getLowLevelElasticClient();
    }

    ESService(RestHighLevelClient restHighLevelClient, RestClient client) {
        this.gson = new GsonBuilder().serializeNulls().create();
        this.restHighLevelClient = restHighLevelClient;
        this.client = client;
    }

    @PreDestroy
    private void close() throws IOException {
        client.close();
    }

    public JsonObject send(Request request) throws IOException{
        Response response = client.performRequest(request);
        int statusCode = response.getStatusLine().getStatusCode();
        if (statusCode != 200) {
            String msg = "Elasticsearch returned code: " + statusCode;
            logger.error(msg);
            throw new IOException(msg);
        }
        return getJSonFromResponse(response);
    }

    /**
     * Executes searches within the result window through msearch and deeper pages through scrolls.
     * The response-size cap applies to each search; deep searches run sequentially.
     */
    public <T> Map<String, T> elasticMultiSend(@NotNull List<MultipleRequests> requests) throws IOException {
        Map<String, T> result = new HashMap<>();
        List<MultipleRequests> ordinaryRequests = new ArrayList<>();
        List<MultipleRequests> deepRequests = new ArrayList<>();
        for (MultipleRequests request : requests) {
            SearchSourceBuilder source = request.getRequest().source();
            int size = source == null || source.size() < 0 ? Const.ES_UNITS.DEFAULT_SIZE : source.size();
            int offset = source == null ? 0 : Math.max(0, source.from());
            if (size > Const.ES_UNITS.MAX_PAGE_SIZE) {
                throw new IOException("Parameter 'first' must not exceed " + Const.ES_UNITS.MAX_PAGE_SIZE);
            }
            if (size > 0 && (long) offset + size > MAX_ES_SIZE) {
                deepRequests.add(request);
            } else {
                ordinaryRequests.add(request);
            }
        }

        try {
            if (!ordinaryRequests.isEmpty()) {
                MultiSearchRequest multiRequests = new MultiSearchRequest();
                ordinaryRequests.forEach(r -> {
                    SearchRequest search = r.getRequest();
                    SearchSourceBuilder source = search.source();
                    if (source != null && source.size() == 0 && source.from() > 0) {
                        // Zero-hit searches still validate from + size; their offset can be ignored.
                        search = new SearchRequest(search).source(source.shallowCopy().from(0));
                    }
                    multiRequests.add(search);
                });
                MultiSearchResponse response = restHighLevelClient.msearch(multiRequests, RequestOptions.DEFAULT);
                result.putAll(getMultiResponse(response.getResponses(), ordinaryRequests));
            }
            for (MultipleRequests request : deepRequests) {
                SearchResponse page = searchPageWithScroll(request.getRequest());
                result.put(request.getName(), (T) request.getTypeMapper().get(page));
            }
            return result;
        } catch (IOException | OpenSearchException e) {
            logger.error("OpenSearch query failed", e);
            throw new IOException("OpenSearch query failed: " + e.getMessage(), e);
        }
    }

    /**
     * Maps msearch items back to their requests by position.
     * Rejects failed or incomplete items so partial results are not presented as complete.
     */
    private <T> Map<String, T> getMultiResponse(MultiSearchResponse.Item[] responses,
                                               List<MultipleRequests> requests) throws IOException {
        Map<String, T> result = new HashMap<>();
        for (int i = 0; i < responses.length; i++) {
            MultipleRequests request = requests.get(i);
            MultiSearchResponse.Item item = responses[i];
            if (item.isFailure()) {
                throw new IOException("OpenSearch query '" + request.getName() + "' failed: "
                        + item.getFailureMessage(), item.getFailure());
            }
            requireCompleteResponse(item.getResponse());
            result.put(request.getName(), (T) request.getTypeMapper().get(item.getResponse()));
        }
        return result;
    }

    /**
     * Retrieves the requested slice using scroll batches.
     * Each call starts from the beginning; scrolls are not reused across API requests.
     * The output list retains the requested hits, while response buffers use additional memory.
     */
    private SearchResponse searchPageWithScroll(SearchRequest original) throws IOException {
        SearchSourceBuilder source = original.source();
        int offset = Math.max(0, source.from());
        int size = source.size() < 0 ? Const.ES_UNITS.DEFAULT_SIZE : source.size();
        SearchRequest request = new SearchRequest(original)
                .source(source.shallowCopy().from(0).size(MAX_ES_SIZE).trackTotalHits(true))
                .scroll(SCROLL_KEEP_ALIVE)
                .allowPartialSearchResults(false);
        List<SearchHit> page = new ArrayList<>();
        String scrollId = null;
        long visited = 0;
        long took = 0;
        try {
            SearchResponse response = restHighLevelClient.search(request, RequestOptions.DEFAULT);
            SearchResponse firstResponse = response;
            while (true) {
                if (response.getScrollId() != null) scrollId = response.getScrollId();
                requireCompleteResponse(response);
                took += response.getTook().getMillis();
                SearchHit[] hits = response.getHits().getHits();
                if (hits.length == 0) break;
                for (SearchHit hit : hits) {
                    if (visited++ >= offset) page.add(hit);
                    if (page.size() == size) break;
                }
                if (page.size() == size) break;
                if (scrollId == null) throw new IOException("OpenSearch did not return a scroll ID");
                SearchScrollRequest next = new SearchScrollRequest(scrollId).scroll(SCROLL_KEEP_ALIVE);
                response = restHighLevelClient.scroll(next, RequestOptions.DEFAULT);
            }
            SearchHits hits = new SearchHits(page.toArray(new SearchHit[0]),
                    firstResponse.getHits().getTotalHits(), firstResponse.getHits().getMaxScore());
            SearchResponseSections sections = new SearchResponseSections(hits,
                    firstResponse.getAggregations(), firstResponse.getSuggest(), false, false,
                    new SearchProfileShardResults(firstResponse.getProfileResults()),
                    firstResponse.getNumReducePhases());
            return new SearchResponse(sections, null, firstResponse.getTotalShards(),
                    firstResponse.getSuccessfulShards(), firstResponse.getSkippedShards(), took,
                    firstResponse.getShardFailures(), firstResponse.getClusters());
        } finally {
            if (scrollId != null) {
                ClearScrollRequest clear = new ClearScrollRequest();
                clear.addScrollId(scrollId);
                try {
                    restHighLevelClient.clearScroll(clear, RequestOptions.DEFAULT);
                } catch (IOException | OpenSearchException e) {
                    logger.warn("Unable to clear OpenSearch scroll; it will expire", e);
                }
            }
        }
    }

    /**
     * Rejects missing, timed-out, shard-failed, or early-terminated responses.
     * A short page is valid when the matching records have been exhausted.
     */
    private void requireCompleteResponse(SearchResponse response) throws IOException {
        if (response == null || response.isTimedOut() || response.getFailedShards() > 0
                || Boolean.TRUE.equals(response.isTerminatedEarly())) {
            throw new IOException("OpenSearch returned an incomplete search response");
        }
    }

    public JsonObject getJSonFromResponse(Response response) throws IOException {
        String responseBody = EntityUtils.toString(response.getEntity());
        JsonObject jsonObject = gson.fromJson(responseBody, JsonObject.class);
        return jsonObject;
    }

    // This function build queries with following rules:
    //  - If a list is empty, query will return empty dataset
    //  - If a list has only one element which is empty string, query will return all data available
    //  - If a list is null, query will return all data available
    public Map<String, Object> buildListQuery(Map<String, Object> params, Set<String> excludedParams) {
        return buildListQuery(params, excludedParams, false);
    }

    public Map<String, Object> buildListQuery() {
        return buildListQuery(Map.of(), Set.of(), true);
    }

    public Map<String, Object> buildListQuery(Map<String, Object> params, Set<String> excludedParams, boolean ignoreCase) {
        Map<String, Object> result = new HashMap<>();

        List<Object> filter = new ArrayList<>();
        for (var key: params.keySet()) {
            if (excludedParams.contains(key)) {
                continue;
            }
            List<String> valueSet = formatParameter(params.get(key));
            if (ignoreCase) {
                List<String> lowerCaseValueSet = new ArrayList<>();
                for (String value: valueSet) {
                    lowerCaseValueSet.add(value.toLowerCase());
                }
                valueSet = lowerCaseValueSet;
            }
            // list with only one empty string [""] means return all records
            if (valueSet.size() == 1) {
                if (valueSet.get(0).equals("")) {
                    continue;
                }
            }
            filter.add(Map.of(
                    "terms", Map.of( key, valueSet)
            ));
        }

        result.put("query", Map.of("bool", Map.of("filter", filter)));
        return result;
    }

    public Map<String, Object> buildFacetFilterQuery(Map<String, Object> params) throws IOException {
        return buildFacetFilterQuery(params, Set.of());
    }

    public Map<String, Object> buildFacetFilterQuery(Map<String, Object> params, Set<String> rangeParams)  throws IOException {
        return buildFacetFilterQuery(params, rangeParams, Set.of());
    }

    public Map<String, Object> buildFacetFilterQuery(Map<String, Object> params, Set<String> rangeParams, Set<String> excludedParams) throws IOException {
        Map<String, Object> result = new HashMap<>();

        List<Object> filter = new ArrayList<>();
        for (var key: params.keySet()) {
            if (excludedParams.contains(key)) {
                continue;
            }

            if (rangeParams.contains(key)) {
                // Range parameters, should contain two doubles, first lower bound, then upper bound
                // Any other values after those two will be ignored
                List<Double> bounds = (List<Double>) params.get(key);
                if (bounds.size() >= 2) {
                    Double lower = bounds.get(0);
                    Double higher = bounds.get(1);
                    if (lower == null && higher == null) {
                        throw new IOException("Lower bound and Upper bound can't be both null!");
                    }
                    Map<String, Double> range = new HashMap<>();
                    if (lower != null) {
                        range.put("gte", lower);
                    }
                    if (higher != null) {
                        range.put("lte", higher);
                    }
                    filter.add(Map.of(
                            "range", Map.of( key, range)
                    ));
                }
            } else {
                // Term parameters (default)
                List<String> valueSet = formatParameter(params.get(key));
                if (valueSet.size() > 0) {
                    filter.add(Map.of(
                            "terms", Map.of( key, valueSet)
                    ));
                }
            }
        }

        result.put("query", Map.of("bool", Map.of("filter", filter)));
        return result;
    }

    public Map<String, Object> addAggregations(Map<String, Object> query, String[] termAggNames) {
        return addAggregations(query, termAggNames, new String[]{});
    }

    public Map<String, Object> addAggregations(Map<String, Object> query, String[] termAggNames, String[] rangeAggNames) {
        Map<String, Object> newQuery = new HashMap<>(query);
        newQuery.put("size", 0);
        newQuery.put("aggregations", getAllAggregations(termAggNames, rangeAggNames));
        return newQuery;
    }

    public void addSubAggregations(Map<String, Object> query, String mainAggName, String[] subTermAggNames) {
        addSubAggregations(query, mainAggName, subTermAggNames, new String[]{});
    }

    public void addSubAggregations(Map<String, Object> query, String mainAggName, String[] subTermAggNames, String[] subRangeAggNames) {
        Map<String, Object> mainAgg = (Map<String, Object>) ((Map<String, Object>) query.get("aggregations")).get(mainAggName);
        Map<String, Object> subAggs = getAllAggregations(subTermAggNames, subRangeAggNames);
        mainAgg.put("aggregations", subAggs);
    }

    private Map<String, Object> getAllAggregations(String[]  termAggNames, String[] rangeAggNames) {
        Map<String, Object> aggs = new HashMap<>();
        for (String aggName: termAggNames) {
            // Terms
            aggs.put(aggName, getTermAggregation(aggName));
        }

        for (String aggName: rangeAggNames) {
            // Range
            aggs.put(aggName, getRangeAggregation(aggName));
        }
        return aggs;
    }

    private Map<String, Object> getTermAggregation(String aggName) {
        Map<String, Object> agg = new HashMap<>();
        agg.put("terms", Map.of("field", aggName, "size", MAX_ES_SIZE));
        return agg;
    }

    private Map<String, Object> getRangeAggregation(String aggName) {
        Map<String, Object> agg = new HashMap<>();
        agg.put("stats", Map.of("field", aggName));
        return agg;
    }

    public Map<String, JsonArray> collectTermAggs(JsonObject jsonObject, String[] termAggNames) {
        Map<String, JsonArray> data = new HashMap<>();
        JsonObject aggs = jsonObject.getAsJsonObject("aggregations");
        for (String aggName: termAggNames) {
            // Terms buckets
            data.put(aggName, aggs.getAsJsonObject(aggName).getAsJsonArray("buckets"));
        }
        return data;
    }

    public List<String> collectTerms(JsonObject jsonObject, String aggName) {
        List<String> data = new ArrayList<>();
        JsonObject aggs = jsonObject.getAsJsonObject("aggregations");
        JsonArray buckets = aggs.getAsJsonObject(aggName).getAsJsonArray("buckets");
        for (var bucket: buckets) {
            data.add(bucket.getAsJsonObject().get("key").getAsString());
        }
        return data;
    }

    public Map<String, JsonObject> collectRangeAggs(JsonObject jsonObject, String[] rangeAggNames) {
        Map<String, JsonObject> data = new HashMap<>();
        JsonObject aggs = jsonObject.getAsJsonObject("aggregations");
        for (String aggName: rangeAggNames) {
            // Range/stats
            data.put(aggName, aggs.getAsJsonObject(aggName));
        }
        return data;
    }



    public List<String> collectBucketKeys(JsonArray buckets) {
        List<String> keys = new ArrayList<>();
        for (var bucket: buckets) {
            keys.add(bucket.getAsJsonObject().get("key").getAsString());
        }
        return keys;
    }

    public List<String> collectField(Request request, String fieldName) throws IOException {
        List<String> results = new ArrayList<>();

        request.addParameter("scroll", "10S");
        JsonObject jsonObject = send(request);
        JsonArray searchHits = jsonObject.getAsJsonObject("hits").getAsJsonArray("hits");

        while (searchHits != null && searchHits.size() > 0) {
            logger.info("Current " + fieldName + " records: " + results.size() + " collecting...");
            for (int i = 0; i < searchHits.size(); i++) {
                String value = searchHits.get(i).getAsJsonObject().get("_source").getAsJsonObject().get(fieldName).getAsString();
                results.add(value);
            }

            Request scrollRequest = new Request("POST", SCROLL_ENDPOINT);
            String scrollId = jsonObject.get("_scroll_id").getAsString();
            Map<String, Object> scrollQuery = Map.of(
                    "scroll", "10S",
                    "scroll_id", scrollId
            );
            scrollRequest.setJsonEntity(gson.toJson(scrollQuery));
            jsonObject = send(scrollRequest);
            searchHits = jsonObject.getAsJsonObject("hits").getAsJsonArray("hits");
        }

        String scrollId = jsonObject.get("_scroll_id").getAsString();
        Request clearScrollRequest = new Request("DELETE", SCROLL_ENDPOINT);
        clearScrollRequest.setJsonEntity("{\"scroll_id\":\"" + scrollId +"\"}");
        send(clearScrollRequest);

        return results;
    }

    public int getTotalHits(JsonObject jsonObject) {
        return jsonObject.get("hits").getAsJsonObject().get("total").getAsJsonObject().get("value").getAsInt();
    }

    public List<Map<String, Object>> collectPage(Map<String, Object> params, String endpoint, String[][] properties) throws IOException {
        Map<String, Object> query = buildListQuery(params, Set.of(),false);
        Request request = new Request("GET", endpoint);
        return collectPage(request, query, properties);
    }

    public List<Map<String, Object>> collectPage(Request request, Map<String, Object> query, String[][] properties) throws IOException {
        return collectPage(request, query, properties, ESService.MAX_ES_SIZE, 0);
    }

    public List<Map<String, Object>> collectPage(Request request, Map<String, Object> query, String[][] properties, int pageSize, int offset) throws IOException {
        // data over limit of Elasticsearch, have to use roll API
        if (pageSize > MAX_ES_SIZE) {
            throw new IOException("Parameter 'first' must not exceeded " + MAX_ES_SIZE);
        }
        if (pageSize + offset > MAX_ES_SIZE) {
            return collectPageWithScroll(request, query, properties, pageSize, offset);
        }

        // data within limit can use just from/size
        query.put("size", pageSize);
        query.put("from", offset);
        request.setJsonEntity(gson.toJson(query));

        JsonObject jsonObject = send(request);
        return collectPage(jsonObject, properties, pageSize);
    }

    // offset MUST be multiple of pageSize, otherwise the page won't be complete
    private List<Map<String, Object>> collectPageWithScroll(
            Request request, Map<String, Object> query, String[][] properties, int pageSize, int offset) throws IOException {
        final int optimumSize = ( MAX_ES_SIZE / pageSize ) * pageSize;
        if (offset % pageSize != 0) {
            throw new IOException("'offset' must be multiple of 'first'!");
        }
        query.put("size", optimumSize);
        request.setJsonEntity(gson.toJson(query));
        request.addParameter("scroll", "10S");
        JsonObject page = rollToPage(request, offset);
        return collectPage(page, properties, pageSize, offset % optimumSize);
    }

    private JsonObject rollToPage(Request request, int offset) throws IOException {
        int rolledRecords = 0;
        JsonObject jsonObject = send(request);
        String scrollId = jsonObject.get("_scroll_id").getAsString();
        JsonArray searchHits = jsonObject.getAsJsonObject("hits").getAsJsonArray("hits");
        rolledRecords += searchHits.size();

        while (rolledRecords <= offset && searchHits.size() > 0) {
            // Keep roll until correct page
            logger.info("Current records: " + rolledRecords + " collecting...");
            Request scrollRequest = new Request("POST", SCROLL_ENDPOINT);
            Map<String, Object> scrollQuery = Map.of(
                    "scroll", "10S",
                    "scroll_id", scrollId
            );
            scrollRequest.setJsonEntity(gson.toJson(scrollQuery));
            jsonObject = send(scrollRequest);
            scrollId = jsonObject.get("_scroll_id").getAsString();
            searchHits = jsonObject.getAsJsonObject("hits").getAsJsonArray("hits");
            rolledRecords += searchHits.size();
        }

        // Now return page
        scrollId = jsonObject.get("_scroll_id").getAsString();
        Request clearScrollRequest = new Request("DELETE", SCROLL_ENDPOINT);
        clearScrollRequest.setJsonEntity("{\"scroll_id\":\"" + scrollId +"\"}");
        send(clearScrollRequest);
        return jsonObject;
    }

    // Collect a page of data, result will be of pageSize or less if not enough data remains
    public List<Map<String, Object>> collectPage(JsonObject jsonObject, String[][] properties, int pageSize) throws IOException {
        return collectPage(jsonObject, properties, pageSize, 0);
    }

    private List<Map<String, Object>> collectPage(JsonObject jsonObject, String[][] properties, int pageSize, int offset) throws IOException {
        return collectPage(jsonObject, properties, null, pageSize, offset);
    }

    public List<Map<String, Object>> collectPage(JsonObject jsonObject, String[][] properties, String[][] highlights, int pageSize, int offset) throws IOException {
        List<Map<String, Object>> data = new ArrayList<>();

        JsonArray searchHits = jsonObject.getAsJsonObject("hits").getAsJsonArray("hits");
        for (int i = 0; i < searchHits.size(); i++) {
            // skip offset number of documents
            if (i + 1 <= offset) {
                continue;
            }
            Map<String, Object> row = new HashMap<>();
            for (String[] prop: properties) {
                String propName = prop[0];
                String dataField = prop[1];
                JsonElement element = searchHits.get(i).getAsJsonObject().get("_source").getAsJsonObject().get(dataField);
                row.put(propName, getValue(element));
            }
            if (highlights != null) {
                for (String[] highlight: highlights) {
                    String hlName = highlight[0];
                    String hlField = highlight[1];
                    JsonElement element = searchHits.get(i).getAsJsonObject().get("highlight").getAsJsonObject().get(hlField);
                    if (element != null) {
                        row.put(hlName, ((List<String>)getValue(element)).get(0));
                    }
                }
            }
            data.add(row);
            if (data.size() >= pageSize) {
                break;
            }
        }
        return data;
    }

    public List<Map<String, Object>> getFilteredGroupCount(Map<String, Object> params, String endpoint, String aggregationField) throws IOException {
        return getFilteredGroupCount(params, endpoint, new String[]{aggregationField});
    }

    public List<Map<String, Object>> getFilteredGroupCount(Map<String, Object> params, String endpoint, String[] aggregationFields) throws IOException {
        Map<String, Object> query = buildFacetFilterQuery(params);
        query = addAggregations(query, aggregationFields);
        Request request = new Request("GET", endpoint);
        request.setJsonEntity(gson.toJson(query));
        JsonObject result = send(request);
        List<Map<String, Object>> groupCounts = new ArrayList<>();
        JsonArray buckets = result
                .getAsJsonObject("aggregations")
                .getAsJsonObject("diagnoses")
                .getAsJsonArray("buckets");
        for (JsonElement element: buckets){
            JsonObject groupCount = element.getAsJsonObject();
            String group = groupCount.get("key").getAsString();
            groupCounts.add(
                    Map.of(
                            "group", group,
                            "subjects", groupCount.get("doc_count").getAsInt()
                    )
            );
        }
        return groupCounts;
    }

    // Convert JsonElement into Java collections and primitives
    private Object getValue(JsonElement element) {
        Object value = null;
        if (element == null || element.isJsonNull()) {
            return null;
        } else if (element.isJsonObject()) {
            value = new HashMap<String, Object>();
            JsonObject object = element.getAsJsonObject();
            for (String key: object.keySet()) {
                ((Map<String, Object>) value).put(key, getValue(object.get(key)));
            }
        } else if (element.isJsonArray()) {
            value = new ArrayList<>();
            for (JsonElement entry: element.getAsJsonArray()) {
                ((List<Object>)value).add(getValue(entry));
            }
        } else {
            value = element.getAsString();
        }
        return value;
    }

    private List<String> formatParameter(Object param){
        if (param instanceof List) {
            return (List<String>) param;
        } else {
            String value = (String)param;
            return List.of(value);
        }
    }
}