package archfixture.datasource;

import archfixture.query.QueryService;

/** Violates: datasource depends on query. */
public class QueryCaller {
    QueryService queries;
}
