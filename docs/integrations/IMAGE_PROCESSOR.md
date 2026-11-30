# Image processor (`pinisi-processor-image`)

Optional module. It implements the `MediaProcessor` SPI using only the JDK (`java.desktop`), so it adds no
third-party dependency and no native binaries. Pinisi core never depends on it; wire it into
`IngestionService` explicitly.

```java
var processor = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(384));
var ingestion = new IngestionService("my-provider", catalog, embeddings, vectors, null /* lexical */,
        processor, checkpoints, Clock.systemUTC());
```

## What happens to each image

1. The format is identified from the bytes. The source's declared content type is only a hint and is ignored.
2. Width and height are read from the header and compared with `maxPixels` **before** any pixel memory is
   allocated. A 150-byte file declaring a 100,000 x 100,000 canvas is rejected as `LIMIT_EXCEEDED`.
3. The image is decoded (with source subsampling when it is far larger than the target).
4. Any color model becomes opaque sRGB; transparency is flattened onto white.
5. The longest side is scaled down to `maxLongSide`, keeping the aspect ratio. Images are never enlarged.
6. JPEG EXIF orientation (1-8) is applied, so the provider sees the image upright.
7. The result is re-encoded as PNG (default, lossless) or JPEG. Source metadata (EXIF, GPS, device ids, ICC
   profile) is not carried over, so none of it reaches the embedding provider.

Facts extracted along the way are merged into the asset metadata and are therefore filterable at search time:
`image.format`, `image.width`, `image.height` (as displayed, after orientation), `image.orientation`,
`image.normalizedWidth`, `image.normalizedHeight`. The processor's id is recorded on every vector as `processor`.

## Failures

Every failure is a `MediaProcessingException` with a machine-readable reason, reported per object by
`IngestionService` (for example `CORRUPT: Image is corrupt or truncated`). One bad file never stops a run.

| Reason | Meaning |
| --- | --- |
| `UNSUPPORTED_TYPE` | Not an image type this processor handles. |
| `UNSUPPORTED_FORMAT` | Unrecognized bytes, or an encoding the JDK cannot decode (see below). |
| `CORRUPT` | Recognized format, but truncated or damaged. |
| `LIMIT_EXCEEDED` | Over `maxEncodedBytes` or `maxPixels`. |

A file that fails stays `FAILED` and is retried on every run while its source version is unchanged.

## Limits and platform notes

- Formats: PNG, JPEG, GIF, BMP, TIFF. **Not supported** (rejected as `UNSUPPORTED_FORMAT`): WebP, HEIC/HEIF, AVIF,
  SVG, RAW, and CMYK/YCCK JPEGs. Supporting them needs native codecs or third-party libraries and would be a
  separate optional module.
- Animated GIFs and multi-page TIFFs: the first frame only.
- Truncated or damaged JPEGs are rejected. The JDK decoder would otherwise return a half-fabricated picture
  without an exception; the processor turns its damage warnings into failures. Extra bytes after the end
  marker are tolerated.
- EXIF orientation is read from JPEG only.
- Memory: decoding costs about 4 bytes per pixel (100 MB for a 25 MP image, the default `maxPixels`). Budget
  `maxPixels x concurrent ingestions x 4`.
- Decoding cannot be interrupted once it starts. Bound work with `maxPixels` and your own concurrency.
- Requires the `java.desktop` module (present in standard JDKs; absent from `jlink` images that omit it).

## Output is part of what a vector means

Changing `maxLongSide`, the output format or the JPEG quality changes the pixels the model sees, and therefore
the vectors. Treat such a change like a model change: use a new embedding space or collection rather than mixing
vectors from different preprocessing in one index. Existing checkpoints do not notice processor configuration
changes.
