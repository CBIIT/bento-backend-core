package gov.nih.nci.bento.model.search.filter;

import gov.nih.nci.bento.model.search.query.QueryFactory;
import org.opensearch.search.builder.SearchSourceBuilder;

public class PaginationFilter extends AbstractFilter {

    public PaginationFilter(FilterParam param) {
        super(param);
    }

    @Override
    SearchSourceBuilder getFilter(FilterParam param, QueryFactory bentoParam) {
        FilterParam.Pagination page = param.getPagination();
        SearchSourceBuilder source = new SearchSourceBuilder()
                .query(
                        bentoParam.getQuery()
                )
                .from(page.getOffSet())
                .sort(
                        page.getOrderBy(),
                        page.getSortDirection())
                .size(page.getPageSize());
        // Use the configured tie-breaker to stabilize ordering when primary sort values repeat.
        String tieBreaker = param.getSecondSortField();
        if (tieBreaker != null && !tieBreaker.isBlank() && !tieBreaker.equals(page.getOrderBy())) {
            source.sort(tieBreaker, page.getSortDirection());
        }
        return source;
    }
}
