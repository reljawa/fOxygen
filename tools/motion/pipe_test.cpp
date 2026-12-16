// Linux host: exercise the production relay, including interrupted and partial transfers.
#include <algorithm>
#include <cassert>
#include <csignal>
#include <cstdio>
#include <errno.h>
#include <fcntl.h>
#include <thread>
#include <unistd.h>
#include <vector>

static int mode, calls;
static ssize_t inject(int input, loff_t* offIn, int out, loff_t* offOut, size_t size, unsigned flags) {
    ++calls;
    if (mode == 1 && calls == 1) { errno = EINTR; return -1; }
    if (mode == 2 || (mode == 3 && calls == 3)) { errno = EINVAL; return -1; }
    return splice(input, offIn, out, offOut, size, flags);
}
#define splice inject
#include "../../server/src/main/cpp/plugin_pipe.cpp"
#undef splice

int main() {
    signal(SIGPIPE, SIG_IGN);
    for (size_t size : {0, 1, 32768, 65537, 8 * 1024 * 1024 + 113}) {
        std::vector<unsigned char> pattern(size);
        for (size_t i = 0; i < size; ++i) pattern[i] = (i * 131 + (i >> 13)) % 251;
        FILE* file = tmpfile();
        assert(file && (!size || fwrite(pattern.data(), 1, size, file) == size));
        for (mode = 0; mode < 5; ++mode) {
            rewind(file);
            calls = 0;
            int ends[2];
            assert(pipe(ends) == 0);
            std::vector<unsigned char> received;
            if (mode == 4) close(ends[0]);
            std::thread consumer([&] {
                if (mode == 4) return;
                unsigned char data[4093];
                ssize_t n;
                while ((n = read(ends[0], data, sizeof(data))) > 0)
                    received.insert(received.end(), data, data + n);
                assert(n == 0);
                close(ends[0]);
            });
            bool done = relay_file(fileno(file), ends[1]);
            if (mode == 2 || (mode == 3 && size > 131072)) assert(!done);
            if (!done) {
                // Same offsets and descriptor ownership as the stream fallback.
                unsigned char data[65536];
                ssize_t n;
                while ((n = read(fileno(file), data, sizeof(data))) > 0) {
                    for (ssize_t i = 0; i < n;) {
                        ssize_t sent = write(ends[1], data + i, n - i);
                        assert(sent > 0);
                        i += sent;
                    }
                }
                assert(n == 0);
            }
            close(ends[1]);
            consumer.join();
            if (mode != 4) assert(pattern == received);
        }
        fclose(file);
    }
    puts("PASS 25 pipe cases, EINTR, unsupported, partial fallback, early close");
}
