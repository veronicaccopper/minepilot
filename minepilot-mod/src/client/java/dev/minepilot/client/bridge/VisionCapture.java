package dev.minepilot.client.bridge;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.minepilot.MinePilot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Iterator;

public final class VisionCapture {
	private VisionCapture() {}

	public static JsonObject captureJpeg(Minecraft client, int maxWidth, int maxHeight, float quality) {
		if (client == null || client.getMainRenderTarget() == null) {
			return null;
		}
		int safeW = Math.max(160, Math.min(1280, maxWidth));
		int safeH = Math.max(90, Math.min(720, maxHeight));
		float safeQ = Math.max(0.2f, Math.min(0.95f, quality));

		try (NativeImage raw = Screenshot.takeScreenshot(client.getMainRenderTarget())) {
			int srcW = raw.getWidth();
			int srcH = raw.getHeight();
			double scale = Math.min(1.0, Math.min((double) safeW / srcW, (double) safeH / srcH));
			int outW = Math.max(1, (int) Math.round(srcW * scale));
			int outH = Math.max(1, (int) Math.round(srcH * scale));

			BufferedImage img = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
			for (int y = 0; y < outH; y++) {
				int sy = Math.min(srcH - 1, (y * srcH) / outH);
				for (int x = 0; x < outW; x++) {
					int sx = Math.min(srcW - 1, (x * srcW) / outW);
					int abgr = raw.getPixelRGBA(sx, sy);
					int r = abgr & 0xFF;
					int g = (abgr >> 8) & 0xFF;
					int b = (abgr >> 16) & 0xFF;
					img.setRGB(x, y, (r << 16) | (g << 8) | b);
				}
			}

			ByteArrayOutputStream out = new ByteArrayOutputStream(24576);
			Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
			if (writers.hasNext()) {
				ImageWriter writer = writers.next();
				try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
					writer.setOutput(ios);
					ImageWriteParam param = writer.getDefaultWriteParam();
					if (param.canWriteCompressed()) {
						param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
						param.setCompressionQuality(safeQ);
					}
					writer.write(null, new IIOImage(img, null, null), param);
				} finally {
					writer.dispose();
				}
			} else {
				ImageIO.write(img, "jpeg", out);
			}

			byte[] bytes = out.toByteArray();
			JsonObject res = new JsonObject();
			res.addProperty("width", outW);
			res.addProperty("height", outH);
			res.addProperty("mimeType", "image/jpeg");
			res.addProperty("bytes", bytes.length);
			res.addProperty("timestamp", System.currentTimeMillis());
			res.addProperty("imageBase64", Base64.getEncoder().encodeToString(bytes));
			return res;
		} catch (Exception ex) {
			MinePilot.LOGGER.warn("MinePilot vision capture failed.", ex);
			return null;
		}
	}
}
