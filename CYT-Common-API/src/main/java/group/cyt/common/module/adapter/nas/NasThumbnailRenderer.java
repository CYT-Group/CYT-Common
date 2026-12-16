package group.cyt.common.module.adapter.nas;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

final class NasThumbnailRenderer {
  static final int MAX_OUTPUT_BYTES = 128 * 1024;
  private static final long MAX_IMAGE_PIXELS = 24_000_000;
  private static final Set<String> IMAGE_FORMATS = Set.of("png", "jpeg", "gif", "bmp", "webp");

  record Preview(byte[] jpeg, int width, int height) {}

  static final class Unavailable extends Exception {
    final String reason;

    Unavailable(String reason) {
      this.reason = reason;
    }
  }

  private NasThumbnailRenderer() {}

  static Preview image(byte[] bytes, int edge) throws IOException, Unavailable {
    if (FileHeaderInspector.inspect(bytes, null, false).get("format") instanceof String format
        && IMAGE_FORMATS.contains(format)) {
      try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
        var readers = ImageIO.getImageReaders(input);
        if (!readers.hasNext()) throw new Unavailable("unsupported_format");
        var reader = readers.next();
        try {
          reader.setInput(input, true, true);
          int width = reader.getWidth(0), height = reader.getHeight(0);
          if (width < 1 || height < 1 || (long) width * height > MAX_IMAGE_PIXELS)
            throw new Unavailable("pixel_limit");
          var param = reader.getDefaultReadParam();
          int subsampling = Math.max(1, Math.max(width, height) / (edge * 2));
          param.setSourceSubsampling(subsampling, subsampling, 0, 0);
          return resize(reader.read(0, param), edge, width, height);
        } finally {
          reader.dispose();
        }
      }
    }
    throw new Unavailable("unsupported_format");
  }

  static Preview resize(BufferedImage source, int edge, int originalWidth, int originalHeight)
      throws IOException, Unavailable {
    double scale = Math.min(1.0, (double) edge / Math.max(originalWidth, originalHeight));
    int width = Math.max(1, (int) Math.round(originalWidth * scale));
    int height = Math.max(1, (int) Math.round(originalHeight * scale));
    var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    try {
      graphics.setColor(Color.WHITE);
      graphics.fillRect(0, 0, width, height);
      graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      graphics.drawImage(source, 0, 0, width, height, null);
    } finally {
      graphics.dispose();
    }
    var output = new ByteArrayOutputStream();
    if (!ImageIO.write(image, "jpeg", output) || output.size() > MAX_OUTPUT_BYTES)
      throw new Unavailable("preview_size_limit");
    return new Preview(output.toByteArray(), width, height);
  }

  static boolean videoContainer(byte[] bytes) {
    return bytes.length >= 12 && switch (new String(bytes, 4, 4, java.nio.charset.StandardCharsets.US_ASCII)) {
      case "ftyp", "moov", "mdat", "wide", "free" -> true;
      default -> false;
    };
  }

  static Preview video(byte[] bytes, int edge, long deadline)
      throws IOException, Unavailable, InterruptedException {
    if (!videoContainer(bytes)) throw new Unavailable("unsupported_format");
    Path input = Files.createTempFile("common-nas-video-", ".mp4");
    try {
      Files.write(input, bytes);
      return renderVideo(input, edge, deadline);
    } finally {
      remove(input);
    }
  }

  static Preview video(Path input, int edge, long deadline)
      throws IOException, Unavailable, InterruptedException {
    try (var source = Files.newInputStream(input)) {
      if (!videoContainer(source.readNBytes(12))) throw new Unavailable("unsupported_format");
    }
    return renderVideo(input, edge, deadline);
  }

  private static Preview renderVideo(Path input, int edge, long deadline)
      throws IOException, Unavailable, InterruptedException {
    Path output = null;
    Process process = null;
    try {
      output = Files.createTempFile("common-nas-preview-", ".jpg");
      String scale = "scale=w=min(" + edge + "\\,iw):h=min(" + edge
          + "\\,ih):force_original_aspect_ratio=decrease:flags=area,setsar=1";
      try {
        var command = new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error", "-y",
                "-max_alloc", "33554432", "-filter_threads", "1", "-protocol_whitelist", "fd,pipe",
                "-f", "mov", "-enable_drefs", "0", "-use_absolute_path", "0",
                "-max_pixels", "9216000", "-threads", "1", "-i", "fd:",
                "-map", "0:V:0", "-frames:v", "1", "-vf", scale,
                "-c:v", "mjpeg", "-threads", "1", "-q:v", "5",
                "-fs", Integer.toString(MAX_OUTPUT_BYTES), "-f", "image2pipe", "pipe:1")
            .redirectInput(input.toFile())
            .redirectOutput(output.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        command.environment().keySet().removeIf(
            name -> !name.equalsIgnoreCase("PATH") && !name.equalsIgnoreCase("SystemRoot"));
        process = command.start();
      } catch (IOException e) {
        throw new Unavailable("video_decoder_unavailable");
      }
      long wait = Math.max(0, Math.min(TimeUnit.SECONDS.toNanos(4), deadline - System.nanoTime()));
      if (!process.waitFor(wait, TimeUnit.NANOSECONDS)) throw new Unavailable("preview_timeout");
      if (process.exitValue() != 0 || Files.size(output) == 0)
        throw new Unavailable("invalid_or_unsupported_video");
      if (Files.size(output) > MAX_OUTPUT_BYTES) throw new Unavailable("preview_size_limit");
      byte[] jpeg = Files.readAllBytes(output);
      try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(jpeg))) {
        var reader = ImageIO.getImageReadersByFormatName("jpeg").next();
        try {
          reader.setInput(stream, true, true);
          return new Preview(jpeg, reader.getWidth(0), reader.getHeight(0));
        } finally {
          reader.dispose();
        }
      }
    } finally {
      if (process != null && process.isAlive()) {
        process.destroyForcibly();
        Path partial = output;
        process.onExit().thenRun(() -> {
          remove(input);
          remove(partial);
        });
      } else {
        remove(output);
      }
    }
  }

  static void remove(Path file) {
    if (file == null) return;
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      file.toFile().deleteOnExit();
    }
  }
}
