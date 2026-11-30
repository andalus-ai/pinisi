package ai.andalus.pinisi.api;

/** A byte range represented as a zero-based offset and a positive length. */
public record ByteRange(long offset, long length) {
    public ByteRange {
        if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
        if (length < 1) throw new IllegalArgumentException("length must be positive");
        try { Math.addExact(offset, length); }
        catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("byte range exceeds the supported address space", overflow);
        }
    }
    public long endExclusive() { return offset + length; }
}
