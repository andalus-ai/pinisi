package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lexical retrieval strategy backed by a collection-scoped BM25 index. */
public final class Bm25LexicalRetrievalStrategy implements RetrievalStrategy {
    private static final int MANIFEST_SCAN_PAGE_SIZE = 256;
    @Override public String id() { return "lexical-bm25"; }

    @Override
    public List<SearchResult> retrieve(RetrievalContext context) {
        SearchQuery query = context.query();
        List<String> texts = query.inputs().stream().map(Bm25LexicalRetrievalStrategy::requireTextQuery).toList();
        var index = context.requireLexicalIndex();
        if (!context.collection().definition().indexedModalities().containsAll(query.targetModalities()))
            throw new IllegalArgumentException("Query targets a modality not indexed by collection " + context.collection().id());
        int candidateLimit = Math.addExact(query.offset(), query.limit());
        SegmentManifestVisibility visibility = new SegmentManifestVisibility(context);
        Map<String, SearchResult> fused = new HashMap<>();

        for (String text : texts) {
            List<LexicalMatch> matches = searchCandidates(context, text, query, candidateLimit, visibility);
            for (LexicalMatch match : matches) {
                LexicalDocument document = match.document();
                SearchResultAggregation.add(fused, document.asset(), document.segment(), match.score(),
                        query.resultGranularity());
            }
        }
        List<SearchResult> ranked = SearchResultAggregation.ranked(fused);
        return ranked.stream().skip(query.offset()).limit(query.limit()).toList();
    }

    private static List<LexicalMatch> searchCandidates(RetrievalContext context, String text, SearchQuery query,
            int candidateLimit, SegmentManifestVisibility visibility) {
        var index = context.requireLexicalIndex();
        if (!visibility.enabled())
            return index.search(context.collection(), text, query.targetModalities(), query.metadataFilters(),
                    query.resultGranularity(), 0, candidateLimit);

        List<LexicalMatch> visible = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        int offset = 0;
        while (identities.size() < candidateLimit) {
            List<LexicalMatch> page = index.search(context.collection(), text, query.targetModalities(),
                    query.metadataFilters(), ResultGranularity.SEGMENT, offset, MANIFEST_SCAN_PAGE_SIZE);
            if (page.isEmpty()) break;
            offset += page.size();
            for (LexicalMatch match : page) {
                LexicalDocument document = match.document();
                if (visibility.lexicalVisible(document)
                        && identities.add(identity(document, query.resultGranularity()))) {
                    visible.add(match);
                    if (identities.size() == candidateLimit) break;
                }
            }
            if (page.size() < MANIFEST_SCAN_PAGE_SIZE) break;
        }
        return List.copyOf(visible);
    }

    private static String identity(LexicalDocument document, ResultGranularity granularity) {
        if (granularity == ResultGranularity.ASSET) return document.asset().id();
        return document.segment().map(segment -> segment.qualifiedId()).orElse(document.asset().id());
    }

    private static String requireTextQuery(EmbeddingInput input) {
        if (input.content() instanceof TextContent text) return text.text();
        throw new IllegalArgumentException("BM25 lexical retrieval requires text query inputs; input "
                + input.id() + " uses " + input.content().mediaType());
    }
}
