import java.util.Random;

// Run against the host cdylib with -Xcheck:jni. Uses the actual compiled Kotlin bridge.
import com.ayaf.personalassistant.voice.audio.NativeAudio;

class AudioSmoke {
    public static void main(String[] args) {
        NativeAudio audio = NativeAudio.INSTANCE;
        char[] text = "**Hi** 3.14! Next".toCharArray();
        int frameInfo = audio.phrase(text, text.length, false);
        if ((frameInfo >>> 16) != 13 || !new String(text, 0, frameInfo & 65535).equals("Hi 3.14! ")) throw new AssertionError();
        if (audio.phrase(text, 181, true) != -1) throw new AssertionError();
        Random rng = new Random(31);
        byte[] bytes = new byte[8192];
        float[] out = new float[4096];
        for (int frame = 0; frame < 500; frame++) {
            rng.nextBytes(bytes);
            if (audio.convert(bytes, bytes.length, out) != out.length) throw new AssertionError();
            for (int i = 0; i < out.length; i++) {
                int v = (bytes[i * 2] & 255) | (bytes[i * 2 + 1] << 8);
                if (out[i] != v / 32768f) throw new AssertionError(i);
            }
        }
        if (audio.convert(bytes, 2, new float[1]) != 1) throw new AssertionError();
        for (int bad : new int[]{-2, 0, 1, 8191, 8194}) {
            if (audio.convert(bytes, bad, out) != 0) throw new AssertionError();
            if (audio.endpoint(bytes, bad, 42L) != 42L) throw new AssertionError();
        }
        if (audio.convert(bytes, 2, out) != 0) throw new AssertionError();
        long state = audio.endpoint(bytes, bytes.length, 0L);
        byte[] silence = new byte[3200];
        for (int i = 0; i < 20; i++) state = audio.endpoint(silence, silence.length, state);
        if (state <= 0 || audio.endpoint(silence, 2, state) != -1L) throw new AssertionError();
        System.out.println("JNI checks passed");
    }
}
