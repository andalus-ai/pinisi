package ai.andalus.pinisi.processor.image;

import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.MediaProcessor;
import ai.andalus.pinisi.testkit.MediaProcessorContract;

class ImageProcessorContractTest extends MediaProcessorContract {
    @Override protected MediaProcessor createProcessor() { return new ImageProcessor(); }
    @Override protected MediaType supportedType() { return MediaType.IMAGE; }
    @Override protected byte[] validSample() { return Images.encode(Images.quadrants(40, 20), "png"); }
    @Override protected byte[] corruptSample() {
        byte[] png = Images.encode(Images.quadrants(40, 20), "png");
        return java.util.Arrays.copyOf(png, png.length / 2);
    }
}
