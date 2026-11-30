package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Lexical retrieval strategy backed by a collection-scoped BM25 index. */
public final class Bm25LexicalRetrievalStrategy implements RetrievalStrategy {
    @Override
    public String id() {
        return "lexical-bm25";
    }

    @Override
    public List<SearchResult> retrieve(RetrievalContext context) {
        SearchQuery query = context.query();
        List<String> texts = query.inputs().stream().map(Bm25LexicalRetrievalStrategy::requireTextQuery).toList();
        var index = context.requireLexicalIndex();
        if (!context.collection().definition().indexedModalities().containsAll(query.targetModalities())) {
            throw new IllegalArgumentException("Query targets a modality not indexed by collection "
                    + context.collection().id());
        }
        int candidateLimit = Math.addExact(query.offset(), query.limit());
        Map<String, SearchResult> fused = new HashMap<>();

        for (String text : texts) {
            List<LexicalMatch> matches = index.search(context.collection(), text,
                    query.targetModalities(), query.metadataFilters(), 0, candidateLimit);
            for (LexicalMatch match : matches) {
                var asset = match.document().asset();
                fused.merge(match.document().segment().map(value -> "segment:" + value.qualifiedId()).orElse("asset:" + asset.id()),
                        new SearchResult(asset, match.document().segment(), match.score()),
                        (left, right) -> left.score() >= right.score() ? left : right);
            }
        }

        List<SearchResult> ranked = new ArrayList<>(fused.values());
        ranked.sort(Comparator.comparingDouble(SearchResult::score).reversed()
                .thenComparing(SearchResult::hitId));
        return ranked.stream().skip(query.offset()).limit(query.limit()).toList();
    }

    private static String requireTextQuery(EmbeddingInput input) {
        if (input.content() instanceof TextContent text) return text.text();
        throw new IllegalArgumentException("BM25 lexical retrieval requires text query inputs; input "
                + input.id() + " uses " + input.content().mediaType());
    }
}
