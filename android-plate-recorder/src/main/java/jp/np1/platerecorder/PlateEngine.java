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

    private static final java.util.regex.Pattern CLASS_SUFFIX =
            java.util.regex.Pattern.compile("[^0-9A-Z]{0,4}([0-9][0-9ACFHKLMPXY]{2})");
    private final Model detector, reader, textReader;
    private final JSONArray dictionary;
    private final Set<String> regions = new HashSet<>(), designators = new HashSet<>();
    private final JSONArray heads;
    long detectMs, ocrMs;

    PlateEngine(AssetManager assets) throws Exception {
        try (InputStream in = assets.open("plate-model.json");
                Scanner scanner = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            heads = new JSONObject(scanner.next()).getJSONObject("ocr").getJSONArray("heads");
        }
        try (InputStream in = assets.open("ppocrv5_r2-dictionary.json");
                Scanner scanner = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            dictionary = new JSONArray(scanner.next());
        }
        for (int i = 0; i < heads.length(); i++) {
            JSONObject head = heads.getJSONObject(i);
            Set<String> values;
            switch (head.getString("field")) {
                case "region":
                    values = regions;
                    break;
                case "kana":
                    values = designators;
                    break;
                default:
                    continue;
            }
            JSONArray labels = head.getJSONArray("labels");
            for (int j = 0; j < labels.length(); j++) values.add(labels.getString(j));
        }
        regions.remove("");
        for (char letter : "ABEKMTYH".toCharArray()) designators.add(String.valueOf(letter));
        textReader = new Model(assets, "ppocrv6s_r4_w128.tflite");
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
        readPrimary(frame, hit, .06f);
        if (hit.number.isEmpty() && hit.box.width() * frame.getWidth() >= 35) {
            Hit retry = new Hit(hit.box, hit.score);
            readPrimary(frame, retry, .10f);
            if (!retry.number.isEmpty() && retry.confidence >= .72f) {
                hit.number = retry.number;
                hit.confidence = retry.confidence;
                if (hit.region.isEmpty()) hit.region = retry.region;
                if (hit.classification.isEmpty()) hit.classification = retry.classification;
                if (hit.kana.isEmpty()) hit.kana = retry.kana;
            }
        }
        readDetails(frame, hit);
    }

    private void readPrimary(Bitmap frame, Hit hit, float margin) throws JSONException {
        RectF crop = new RectF(hit.box);
        crop.inset(-margin * crop.width(), -margin * crop.height());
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

    private void readDetails(Bitmap frame, Hit hit) throws JSONException {
        if (!hit.number.isEmpty() && hit.box.width() * frame.getWidth() >= 55) {
            String top = readText(frame, hit.box, .01f, -.02f, .99f, .43f);
            for (String region : regions) {
                if (!top.startsWith(region)) continue;
                String tail = top.substring(region.length());
                if (tail.isEmpty() || tail.matches("[0-9?][0-9ACFHKLMPXY?]{0,2}")) {
                    hit.region = region;
                    if (!tail.isEmpty() && !tail.contains("?")) hit.classification = tail;
                    break;
                }
            }
            if (hit.classification.isEmpty()) {
                java.util.regex.Matcher suffix = CLASS_SUFFIX.matcher(top);
                if (suffix.matches()) hit.classification = suffix.group(1);
            }
            if (hit.region.isEmpty()) {
                String region = readText(frame, hit.box, .14f, -.01f, .55f, .38f);
                if (regions.contains(region)) hit.region = region;
            }
            String mark = readText(frame, hit.box, 0, .44f, .24f, .91f);
            if (designators.contains(mark) && !mark.isEmpty()) hit.kana = mark;
        }
    }

    // Preserve the crop's aspect ratio, pad on the right with normalized zero
    // and collapse CTC repeats before checking the plate vocabulary.
    private String readText(Bitmap frame, RectF box, float l, float t, float r, float b)
            throws JSONException {
        Model m = textReader;
        float x = (box.left + l * box.width()) * frame.getWidth();
        float y = (box.top + t * box.height()) * frame.getHeight();
        float w = (r - l) * box.width() * frame.getWidth();
        float h = (b - t) * box.height() * frame.getHeight();
        int used = Math.max(8, Math.min(m.width, Math.round(m.height * w / h)));
        m.canvas.drawColor(0xff808080);
        float sx = used / w, sy = m.height / h;
        m.canvas.save();
        m.canvas.clipRect(0, 0, used, m.height);
        m.canvas.drawBitmap(
                frame,
                null,
                new RectF(
                        -x * sx,
                        -y * sy,
                        (frame.getWidth() - x) * sx,
                        (frame.getHeight() - y) * sy),
                m.filter);
        m.canvas.restore();
        m.bitmap.getPixels(m.pixels, 0, m.width, 0, 0, m.width, m.height);
        m.input.clear();
        for (int i = 0; i < m.pixels.length; i++) {
            int pixel = m.pixels[i];
            for (int shift = 16; shift >= 0; shift -= 8)
                m.input.putFloat(i % m.width < used ? ((pixel >> shift) & 255) / 127.5f - 1f : 0f);
        }
        m.input.rewind();
        m.output.clear();
        m.net.run(m.input, m.output);
        m.output.rewind();
        java.nio.FloatBuffer probabilities = m.output.asFloatBuffer();
        int labels = dictionary.length(), steps = probabilities.capacity() / labels;
        StringBuilder text = new StringBuilder();
        int previous = 0;
        float peak = 0;
        for (int step = 0; step <= steps; step++) {
            int best = 0, offset = step * labels;
            float score = 0;
            if (step < steps) {
                score = probabilities.get(offset);
                for (int i = 1; i < labels; i++) {
                    float value = probabilities.get(offset + i);
                    if (value > score) {
                        best = i;
                        score = value;
                    }
                }
            }
            if (previous != best && previous != 0) {
                text.append(peak < .88f ? "?" : dictionary.getString(previous));
            }
            peak = previous == best ? Math.max(peak, score) : score;
            previous = best;
        }
        return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .replace(" ", "");
    }

    public void close() {
        textReader.close();
        reader.close();
        detector.close();
    }
}
