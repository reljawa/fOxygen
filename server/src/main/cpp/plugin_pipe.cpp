#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <jni.h>
#endif

// Both descriptors are borrowed. Null offsets advance the input even on short
// transfers. A fallback copy must continue at that offset, never replay a prefix.
static bool relay_file(int input, int output) {
    for (;;) {
        const ssize_t count = splice(input, nullptr, output, nullptr, 65536, 0);
        if (count > 0) continue;
        if (count == 0) return true;
        if (errno == EINTR) continue;
        // The consumer closed the pipe. No reason to read any more input.
        return errno == EPIPE;
    }
}

#ifdef __ANDROID__
extern "C" JNIEXPORT jboolean JNICALL
Java_frb_axeron_server_PluginPipe_transfer(JNIEnv *, jobject, jint input, jint output) {
    return relay_file(input, output) ? JNI_TRUE : JNI_FALSE;
}
#endif
