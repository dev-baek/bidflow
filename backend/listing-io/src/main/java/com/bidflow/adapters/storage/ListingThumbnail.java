package com.bidflow.adapters.storage;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Optional;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

final class ListingThumbnail {
    static final int MAX_BYTES = 128 * 1024;
    private static final int MAX_EDGE = 480;
    private static final long MAX_SOURCE_PIXELS = 24_000_000;

    private ListingThumbnail() {}

    static Optional<byte[]> jpeg(byte[] source) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return Optional.empty();
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!"JPEG".equalsIgnoreCase(format) && !"PNG".equalsIgnoreCase(format)) return Optional.empty();
                // ImageIO does not apply EXIF orientation; keep those JPEGs as originals.
                if ("JPEG".equalsIgnoreCase(format) && hasExif(source)) return Optional.empty();
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || (long) width * height > MAX_SOURCE_PIXELS) return Optional.empty();
                int edge = Math.max(width, height);
                double scale = Math.min(1d, (double) MAX_EDGE / edge);
                int subsampling = Math.max(1, edge / MAX_EDGE);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(subsampling, subsampling, 0, 0);
                var decoded = reader.read(0, params);
                var resized = new BufferedImage(Math.max(1, (int) Math.round(width * scale)),
                        Math.max(1, (int) Math.round(height * scale)), BufferedImage.TYPE_INT_RGB);
                var graphics = resized.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, resized.getWidth(), resized.getHeight());
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(decoded, 0, 0, resized.getWidth(), resized.getHeight(), null);
                } finally {
                    graphics.dispose();
                }
                var encoded = new ByteArrayOutputStream();
                if (!ImageIO.write(resized, "jpeg", encoded) || encoded.size() > MAX_BYTES || encoded.size() >= source.length) {
                    return Optional.empty();
                }
                return Optional.of(encoded.toByteArray());
            } finally {
                reader.dispose();
            }
        }
    }

    private static boolean hasExif(byte[] source) {
        for (int i = 0; i <= source.length - 6; i++) {
            if (source[i] == 'E' && source[i + 1] == 'x' && source[i + 2] == 'i'
                    && source[i + 3] == 'f' && source[i + 4] == 0 && source[i + 5] == 0) return true;
        }
        return false;
    }
}
