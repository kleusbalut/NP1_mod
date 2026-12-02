package jp.np1.platerecorder;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.*;
import android.os.SystemClock;

import org.json.*;
import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.util.*;

/** Both models consume upright pixels from the same viewport shown to the driver. */
final class PlateEngine implements AutoCloseable {
    static final class Hit {
        final RectF box;
        final float score;
        String number = "", region = "", classification = "", kana = "";
        float confidence;

        Hit(RectF box, float score) {
            this.box = box;
            this.score = score;
        }
    }

    static final class Model implements AutoCloseable {
        final Interpreter net;
        final int width, height, channels;
        final Bitmap bitmap;
        final Canvas canvas;
        final int[] pixels;
        final ByteBuffer input, output;
        final Tensor in, out;
        final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);

        Model(AssetManager assets, String file) throws IOException {
            try (AssetFileDescriptor fd = assets.openFd(file);
                    FileInputStream stream = new FileInputStream(fd.getFileDescriptor())) {
                net =
                        new Interpreter(
                                stream.getChannel()
                                        .map(
                                                FileChannel.MapMode.READ_ONLY,
                                                fd.getStartOffset(),
                                                fd.getDeclaredLength()),
                                new Interpreter.Options().setNumThreads(3));
            }
            in = net.getInputTensor(0);
            out = net.getOutputTensor(0);
            int[] shape = in.shape();
            width = shape[2];
            height = shape[1];
            channels = shape[3];
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            canvas = new Canvas(bitmap);
            pixels = new int[width * height];
            input = ByteBuffer.allocateDirect(in.numBytes()).order(ByteOrder.nativeOrder());
            output = ByteBuffer.allocateDirect(out.numBytes()).order(ByteOrder.nativeOrder());
        }

        void run(Bitmap frame, RectF dest) {
            canvas.drawColor(0xff727272);
            canvas.drawBitmap(frame, null, dest, filter);
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            boolean floats = in.dataType() == DataType.FLOAT32;
            float scale = in.quantizationParams().getScale();
            int zero = in.quantizationParams().getZeroPoint();
            input.clear();
            for (int pixel : pixels) {
                int r = (pixel >> 16) & 255, g = (pixel >> 8) & 255, b = pixel & 255;
                if (channels == 1) put((77 * r + 150 * g + 29 * b) / 65280f, floats, scale, zero);
                else {
                    put(r / 255f, floats, scale, zero);
                    put(g / 255f, floats, scale, zero);
                    put(b / 255f, floats, scale, zero);
                }
            }
            input.rewind();
            output.clear();
            net.run(input, output);
        }

        void put(float v, boolean floats, float scale, int zero) {
            if (floats) input.putFloat(v);
            else input.put((byte) (Math.round(v / scale) + zero));
        }

        float value(int i) {
            if (out.dataType() == DataType.FLOAT32) return output.getFloat(4 * i);
            int v = output.get(i);
            if (out.dataType() == DataType.UINT8) v &= 255;
            return (v - out.quantizationParams().getZeroPoint())
                    * out.quantizationParams().getScale();
        }

        public void close() {
            net.close();
            bitmap.recycle();
        }
    }

    private final Model detector, reader;
    private final JSONArray heads;
    long detectMs, ocrMs;

    PlateEngine(AssetManager assets) throws Exception {
        try (InputStream in = assets.open("plate-model.json");
                Scanner scanner = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            heads = new JSONObject(scanner.next()).getJSONObject("ocr").getJSONArray("heads");
        }
        detector = new Model(assets, "detector.tflite");
        reader = new Model(assets, "ocr.tflite");
    }

    static float iou(RectF a, RectF b) {
        float intersect =
                Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left))
                        * Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
        return intersect / (a.width() * a.height() + b.width() * b.height() - intersect);
    }

    List<Hit> analyze(Bitmap frame) throws JSONException {
        long start = SystemClock.elapsedRealtime();
        float w = frame.getWidth(), h = frame.getHeight();
        float scale = Math.min(detector.width / w, detector.height / h);
        float dx = (detector.width - w * scale) / 2, dy = (detector.height - h * scale) / 2;
        detector.run(frame, new RectF(dx, dy, dx + w * scale, dy + h * scale));
        int[] dims = detector.out.shape();
        boolean planar = dims[1] < dims[2];
        int cols = Math.min(dims[1], dims[2]), count = Math.max(dims[1], dims[2]);
        ArrayList<Hit> proposals = new ArrayList<>(), kept = new ArrayList<>();
        for (int j = 0; j < count; j++) {
            float score = 0;
            for (int k = 4; k < cols; k++)
                score = Math.max(score, detector.value(planar ? k * count + j : j * cols + k));
            if (score < .25f) continue;
            float[] coords = new float[4];
            for (int k = 0; k < 4; k++)
                coords[k] = detector.value(planar ? k * count + j : j * cols + k);
            boolean normalized = Math.max(coords[0], coords[1]) <= 1.5f;
            float sx = normalized ? detector.width : 1, sy = normalized ? detector.height : 1;
            float cx = (coords[0] * sx - dx) / scale, cy = (coords[1] * sy - dy) / scale;
            float hw = coords[2] * sx / scale / 2, hh = coords[3] * sy / scale / 2;
            RectF box = new RectF((cx - hw) / w, (cy - hh) / h, (cx + hw) / w, (cy + hh) / h);
            if (box.intersect(0, 0, 1, 1) && box.width() * w >= 20 && box.height() * h >= 8)
                proposals.add(new Hit(box, score));
        }
        proposals.sort((a, b) -> Float.compare(b.score, a.score));
        for (Hit hit : proposals) {
            boolean overlap = false;
            for (Hit other : kept)
                if (iou(hit.box, other.box) > .45f) {
                    overlap = true;
                    break;
                }
            if (!overlap) kept.add(hit);
            if (kept.size() == 4) break;
        }
        long middle = SystemClock.elapsedRealtime();
        for (Hit hit : kept) read(frame, hit);
        detectMs = middle - start;
        ocrMs = SystemClock.elapsedRealtime() - middle;
        return kept;
    }

    private void read(Bitmap frame, Hit hit) throws JSONException {
        RectF crop = new RectF(hit.box);
        crop.inset(-.06f * crop.width(), -.06f * crop.height());
        crop.intersect(0, 0, 1, 1);
        float sx = reader.width / crop.width(), sy = reader.height / crop.height();
        reader.run(
                frame,
                new RectF(
                        -crop.left * sx,
                        -crop.top * sy,
                        (1 - crop.left) * sx,
                        (1 - crop.top) * sy));
        int offset = 0;
        float serialConfidence = 1;
        StringBuilder serial = new StringBuilder(), classification = new StringBuilder();
        boolean validClass = true, validSerial = true;
        for (int j = 0; j < heads.length(); j++) {
            JSONObject head = heads.getJSONObject(j);
            JSONArray labels = head.getJSONArray("labels");
            int best = 0;
            float max = reader.value(offset);
            for (int i = 1; i < labels.length(); i++)
                if (reader.value(offset + i) > max) {
                    best = i;
                    max = reader.value(offset + i);
                }
            double sum = 0;
            for (int i = 0; i < labels.length(); i++)
                sum += Math.exp(reader.value(offset + i) - max);
            float probability = (float) (1 / sum);
            String label = labels.getString(best);
            switch (head.getString("field")) {
                case "number":
                    if (probability < .65f || (label.isEmpty() && serial.length() > 0))
                        validSerial = false;
                    serial.append(label);
                    serialConfidence = Math.min(serialConfidence, probability);
                    break;
                case "class":
                    validClass &= probability >= .75f;
                    classification.append(label);
                    break;
                case "region":
                    if (probability >= .75f) hit.region = label;
                    break;
                case "kana":
                    if (probability >= .75f) hit.kana = label;
                    break;
            }
            offset += labels.length();
        }
        if (validSerial && serial.toString().matches("[1-9][0-9]{0,3}"))
            hit.number = serial.toString();
        hit.classification = validClass ? classification.toString() : "";
        hit.confidence = serialConfidence;
    }

    public void close() {
        reader.close();
        detector.close();
    }
}
