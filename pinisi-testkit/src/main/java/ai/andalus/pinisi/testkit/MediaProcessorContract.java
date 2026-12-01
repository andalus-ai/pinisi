package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ProcessedMedia;
import ai.andalus.pinisi.spi.MediaProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reusable behavioral contract for {@link MediaProcessor} providers. Supply the processor plus one valid
 * and one corrupt sample of a type it supports.
 */
public abstract class MediaProcessorContract {
    protected abstract MediaProcessor createProcessor();
    /** The media type of the samples; the processor must support it. */
    protected abstract MediaType supportedType();
    protected abstract byte[] validSample();
    /** Bytes that claim to be {@link #supportedType()} but are not a valid instance of it. */
    protected abstract byte[] corruptSample();

    @Test protected void identifiesItselfAndSupportsTheSampleType() {
        var processor = createProcessor();
        assertNotNull(processor.id());
        assertFalse(processor.id().isBlank());
        assertTrue(processor.supports(supportedType()));
    }

    @Test protected void processesAValidSampleIntoContentOfItsOwnMediaType() {
        ProcessedMedia result = createProcessor().process(supportedType(), null, validSample());
        assertNotNull(result);
        assertEquals(supportedType(), result.content().mediaType());
        assertTrue(result.content().data().length > 0);
    }

    @Test protected void doesNotTrustAWrongContentTypeHint() {
        ProcessedMedia result = createProcessor().process(supportedType(), "text/plain", validSample());
        assertTrue(result.content().data().length > 0);
    }

    @Test protected void rejectsCorruptInputWithATypedExceptionNotACrash() {
        var failure = assertThrows(MediaProcessingException.class,
                () -> createProcessor().process(supportedType(), null, corruptSample()));
        assertNotNull(failure.reason());
        assertNotNull(failure.getMessage());
    }

    @Test protected void rejectsEmptyInput() {
        assertThrows(MediaProcessingException.class, () -> createProcessor().process(supportedType(), null, new byte[0]));
    }

    @Test protected void rejectsATypeItDoesNotSupport() {
        var processor = createProcessor();
        MediaType other = java.util.Arrays.stream(MediaType.values()).filter(t -> !processor.supports(t)).findFirst().orElse(null);
        if (other == null) return; // supports everything: nothing to reject
        var failure = assertThrows(MediaProcessingException.class, () -> processor.process(other, null, validSample()));
        assertEquals(MediaProcessingException.Reason.UNSUPPORTED_TYPE, failure.reason());
    }

    @Test protected void isRepeatableForTheSameInput() {
        var processor = createProcessor();
        var first = processor.process(supportedType(), null, validSample());
        var second = processor.process(supportedType(), null, validSample());
        assertArrayEquals(first.content().data(), second.content().data(), "processing must be deterministic");
        assertEquals(first.metadata(), second.metadata());
    }
}
