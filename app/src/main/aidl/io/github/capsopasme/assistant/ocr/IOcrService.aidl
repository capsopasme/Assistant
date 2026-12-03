// The OCR process (":ocr", OcrService). An image travels as a Bundle: "shm" (SharedMemory with
// RGBA_8888 pixels), "w", "h", "stride" (bytes per row). Null results mean failed or cancelled.
package io.github.capsopasme.assistant.ocr;

import android.os.Bundle;

interface IOcrService {
    /** loads the models (again only when the settings changed); null on success, else the reason */
    String load(int detThreads, boolean detBig, int recThreads, boolean recBig, boolean fp16);
    /** per box: bounds l, t, r, b, then the quad's 8 coordinates */
    float[] detect(in Bundle image, int maxSide);
    /** texts for quads (8 floats each); lines read with less confidence than minConf are "" */
    String[] recognize(in Bundle image, in float[] quads, float minConf);
    /** masks as JSON (cpp/core/masker.h) */
    String planMasks(in Bundle image, String configJson, boolean withText);
    /** stops the running call (it returns null) */
    void cancel();
    /** frees the models; the process exits once nobody is bound */
    void release();
    String stats();
    /**
     * fp32 vs fp16 on text drawn with the system font, with these threads: JSON {"ok", "same",
     * "total" (recognition of the same boxes), "detMatched", "detTotal", "fp32Ms", "fp16Ms"}
     */
    String selfTest(int detThreads, boolean detBig, int recThreads, boolean recBig);
    /** speed of thread / core / precision settings on a rendered screen: JSON (OcrService.benchmarkLocked) */
    String benchmark();
}
