package ai.andalus.pinisi.core;

import ai.andalus.pinisi.testkit.LexicalIndexContract;
import ai.andalus.pinisi.spi.LexicalIndex;

/** Runs the shared SPI conformance suite against the in-memory reference provider. */
class InMemoryLexicalIndexContractTest extends LexicalIndexContract {
    @Override
    protected LexicalIndex createLexicalIndex() {
        return new InMemoryBm25LexicalIndex();
    }
}
