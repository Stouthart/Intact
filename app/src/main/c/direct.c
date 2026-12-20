// The direct output. Android's public players can't ask for an output that bypasses the mixer; the platform's own
// native player (android::AudioTrack in libaudioclient.so) can, with an output flag. That player is not a public
// interface: its functions are found in the libraries the process has already loaded, by reading each library file's
// symbol table and adding the address it is loaded at. Covers Android 14 to 17: 17 added one argument to set().
// Where a phone has no direct output for the device in use, Android itself falls back to its mixer.
#include <android/log.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define SAY(...) __android_log_print(ANDROID_LOG_WARN, "SoPlay", __VA_ARGS__)

#define SET "_ZN7android10AudioTrack3setE19audio_stream_type_tj14audio_format_t20audio_channel_mask_tm" \
            "20audio_output_flags_tRKNS_2wpINS0_19IAudioTrackCallbackEEEiRKNS_2spINS_7IMemoryEEEb15audio_session_t" \
            "NS0_13transfer_typeEPK20audio_offload_info_tRKNS_7content22AttributionSourceStateEPK18audio_attributes_tbfi"

enum { CTOR, SET16, SET17, START, STOP, PAUSE, FLUSH, WRITE, VTABLE, INC, DEC, RATE, FORMAT, LATENCY, UNDERRUNS,
       GRANTED, COUNT };

static const char *const NAMES[COUNT] = {
    [CTOR] = "_ZN7android10AudioTrackC1ERKNS_7content22AttributionSourceStateE",
    [SET16] = SET, // Android 14 to 16
    [SET17] = SET "RKNSt3__112basic_stringIcNSR_11char_traitsIcEENSR_9allocatorIcEEEE", // 17: one text argument more
    [START] = "_ZN7android10AudioTrack5startEv",
    [STOP] = "_ZN7android10AudioTrack4stopEv",
    [PAUSE] = "_ZN7android10AudioTrack5pauseEv",
    [FLUSH] = "_ZN7android10AudioTrack5flushEv",
    [WRITE] = "_ZN7android10AudioTrack5writeEPKvmb",
    [VTABLE] = "_ZTVN7android10AudioTrackE",
    [INC] = "_ZNK7android7RefBase9incStrongEPKv",
    [DEC] = "_ZNK7android7RefBase9decStrongEPKv",
    [RATE] = "_ZNK7android10AudioTrack16getHalSampleRateEv", // What the output behind the stream runs at
    [FORMAT] = "_ZNK7android10AudioTrack12getHalFormatEv",
    [LATENCY] = "_ZN7android10AudioTrack7latencyEv", // From a sample written to the same sample heard, in ms
    [UNDERRUNS] = "_ZNK7android10AudioTrack16getUnderrunCountEv", // The times the output ran out of what it was handed
    [GRANTED] = "_ZNK7android10AudioTrack8isDirectEv", // Whether the direct output asked for was given
};

static uintptr_t fn[COUNT];
static _Atomic bool odd; // A player of a layout this file doesn't know: met once, not made again

typedef void (*ctor_t)(void *self, const void *identity);
typedef int32_t (*set16_t)(void *self, int32_t stream, uint32_t rate, uint32_t format, uint32_t mask, size_t frames,
                           uint32_t flags, const void *callback, int32_t notificationFrames, const void *sharedBuffer,
                           bool canCallJava, int32_t session, int32_t transfer, const void *offloadInfo,
                           const void *identity, const void *attributes, bool doNotReconnect, float maxSpeed,
                           int32_t device);
typedef int32_t (*set17_t)(void *self, int32_t stream, uint32_t rate, uint32_t format, uint32_t mask, size_t frames,
                           uint32_t flags, const void *callback, int32_t notificationFrames, const void *sharedBuffer,
                           bool canCallJava, int32_t session, int32_t transfer, const void *offloadInfo,
                           const void *identity, const void *attributes, bool doNotReconnect, float maxSpeed,
                           int32_t device, const void *codecProvenance);
typedef int32_t (*status_t)(void *self);
typedef void (*void_t)(void *self);
typedef ssize_t (*write_t)(void *self, const void *buffer, size_t size, bool blocking);
typedef uint32_t (*value_t)(const void *self);
typedef bool (*flag_t)(const void *self);
typedef void (*ref_t)(const void *self, const void *id);

struct track {
  void *object;  // android::AudioTrack
  void *counted; // Its reference-counted base
};

// The wanted functions one library file defines, from its symbol table: each offset checked against the file's size.
static void symbols(const uint8_t *file, size_t size, uintptr_t base) {
  const Elf64_Ehdr *eh = (const Elf64_Ehdr *)file;
  if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0 || eh->e_ident[EI_CLASS] != ELFCLASS64 ||
      eh->e_shentsize != sizeof(Elf64_Shdr) || eh->e_shoff > size ||
      eh->e_shnum > (size - eh->e_shoff) / sizeof(Elf64_Shdr))
    return;
  const Elf64_Shdr *sh = (const Elf64_Shdr *)(file + eh->e_shoff);
  for (int s = 0; s < eh->e_shnum; s++) {
    if (sh[s].sh_type != SHT_DYNSYM || sh[s].sh_link >= eh->e_shnum) continue;
    const Elf64_Shdr *names = &sh[sh[s].sh_link];
    if (sh[s].sh_offset > size || sh[s].sh_size > size - sh[s].sh_offset || names->sh_offset > size ||
        names->sh_size == 0 || names->sh_size > size - names->sh_offset)
      continue;
    const Elf64_Sym *sym = (const Elf64_Sym *)(file + sh[s].sh_offset);
    const char *str = (const char *)(file + names->sh_offset);
    if (str[names->sh_size - 1] != '\0') continue; // Each name ends inside the table
    size_t n = sh[s].sh_size / sizeof(Elf64_Sym);
    for (size_t k = 0; k < n; k++) {
      if (sym[k].st_shndx == SHN_UNDEF || sym[k].st_name >= names->sh_size) continue;
      const char *name = str + sym[k].st_name;
      if (name[0] != '_' || name[1] != 'Z') continue;
      for (int i = 0; i < COUNT; i++) {
        if (fn[i] == 0 && strcmp(name, NAMES[i]) == 0) fn[i] = base + sym[k].st_value;
      }
    }
  }
}

// One loaded library: fills in the wanted functions it defines. The audio libraries and libutils.so only.
static int scan(struct dl_phdr_info *info, size_t size, void *data) {
  const char *path = info->dlpi_name;
  if (path == NULL || path[0] != '/') return 0;
  const char *base = strrchr(path, '/') + 1;
  if (strstr(base, "audio") == NULL && strcmp(base, "libutils.so") != 0) return 0;
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  struct stat st;
  if (fd < 0) return 0;
  if (fstat(fd, &st) != 0 || st.st_size < (off_t)sizeof(Elf64_Ehdr)) {
    close(fd);
    return 0;
  }
  const uint8_t *file = mmap(NULL, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
  close(fd);
  if (file == MAP_FAILED) return 0;
  symbols(file, (size_t)st.st_size, info->dlpi_addr);
  munmap((void *)file, st.st_size);
  return 0;
}

// True when this Android has the player in a form this file knows: every function but the five that tell about
// the output (its rate, format, latency, underruns and whether it is direct), and one of the two set() variants.
JNIEXPORT jboolean JNICALL Java_nl_stouthart_soplay_Direct_init(JNIEnv *env, jobject self) {
  dl_iterate_phdr(scan, NULL);
  for (int i = 0; i < COUNT; i++) {
    if (fn[i] != 0 || i >= RATE || i == SET16 || i == SET17) continue;
    SAY("direct: no %s", NAMES[i]);
    return JNI_FALSE;
  }
  if (fn[SET16] == 0 && fn[SET17] == 0) {
    SAY("direct: no set() this file knows");
    return JNI_FALSE;
  }
  return JNI_TRUE;
}

// Opens a stream on the direct output when the phone has one for the device in use; 0 when the player refuses.
// format: 1 = 16-bit, 6 = 24-bit packed. mask: 1 = mono, 3 = stereo.
JNIEXPORT jlong JNICALL Java_nl_stouthart_soplay_Direct_open(JNIEnv *env, jobject self, jint rate, jint format,
                                                             jint mask) {
  if (odd) return 0;
  // The caller's identity (android::content::AttributionSourceState): pid at 8, uid at 12, the rest empty; the
  // server fills in the package from the uid.
  _Alignas(8) uint8_t who[512] = {0};
  int32_t pid = getpid(), uid = getuid();
  memcpy(who + 8, &pid, sizeof pid);
  memcpy(who + 12, &uid, sizeof uid);

  void *object = calloc(1, 0x4000); // Larger than the object on any version: 0x540 bytes on 16, 0x578 on 17
  if (object == NULL) return 0;
  ((ctor_t)fn[CTOR])(object, who);
  intptr_t *table = *(intptr_t **)object;
  if ((uintptr_t)table != fn[VTABLE] + 24 || table[-3] <= 0 || table[-3] > 0x3000) {
    SAY("direct: unexpected object layout"); // Left alone: its own destructor can't be trusted either
    odd = true;
    return 0;
  }
  void *counted = (uint8_t *)object + table[-3];
  ((ref_t)fn[INC])(counted, object);

  _Alignas(8) uint8_t noCallback[16] = {0}, noSharedBuffer[8] = {0}, noText[24] = {0};
  int32_t status;
  if (fn[SET17] != 0) {
    status = ((set17_t)fn[SET17])(object, 3 /* music */, (uint32_t)rate, (uint32_t)format, (uint32_t)mask, 0,
                                  1 /* direct */, noCallback, 0, noSharedBuffer, false, 0, 0, NULL, who, NULL, false,
                                  1.0f, 0, noText);
  } else {
    status = ((set16_t)fn[SET16])(object, 3 /* music */, (uint32_t)rate, (uint32_t)format, (uint32_t)mask, 0,
                                  1 /* direct */, noCallback, 0, noSharedBuffer, false, 0, 0, NULL, who, NULL, false,
                                  1.0f, 0);
  }
  if (status != 0) {
    SAY("direct: set(%d Hz, format %d) -> %d", rate, format, status);
    ((ref_t)fn[DEC])(counted, object); // The last reference: the object frees itself
    return 0;
  }
  struct track *t = malloc(sizeof *t);
  if (t == NULL) {
    ((ref_t)fn[DEC])(counted, object);
    return 0;
  }
  t->object = object;
  t->counted = counted;
  return (jlong)(intptr_t)t;
}

#define TRACK ((struct track *)(intptr_t)handle)

// The rate and the sample format the output behind the stream runs at: the stream's own on a direct output, the
// mixer's otherwise. 0 when this Android doesn't tell.
JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_outputRate(JNIEnv *env, jobject self, jlong handle) {
  return fn[RATE] == 0 ? 0 : (jint)((value_t)fn[RATE])(TRACK->object);
}

JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_outputFormat(JNIEnv *env, jobject self, jlong handle) {
  return fn[FORMAT] == 0 ? 0 : (jint)((value_t)fn[FORMAT])(TRACK->object);
}

JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_latency(JNIEnv *env, jobject self, jlong handle) {
  return fn[LATENCY] == 0 ? 0 : (jint)((value_t)fn[LATENCY])(TRACK->object);
}

// How many times the output ran out of what the stream handed it, since the stream opened. 0 when this Android
// doesn't tell.
JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_underruns(JNIEnv *env, jobject self, jlong handle) {
  return fn[UNDERRUNS] == 0 ? 0 : (jint)((value_t)fn[UNDERRUNS])(TRACK->object);
}

// Whether the stream got a direct output, not a mixer standing in for one: there the server takes the direct flag
// off the stream. True when this Android doesn't tell.
JNIEXPORT jboolean JNICALL Java_nl_stouthart_soplay_Direct_granted(JNIEnv *env, jobject self, jlong handle) {
  return fn[GRANTED] == 0 || ((flag_t)fn[GRANTED])(TRACK->object);
}

JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_start(JNIEnv *env, jobject self, jlong handle) {
  return ((status_t)fn[START])(TRACK->object);
}

JNIEXPORT void JNICALL Java_nl_stouthart_soplay_Direct_pause(JNIEnv *env, jobject self, jlong handle) {
  ((void_t)fn[PAUSE])(TRACK->object);
}

JNIEXPORT void JNICALL Java_nl_stouthart_soplay_Direct_flush(JNIEnv *env, jobject self, jlong handle) {
  ((void_t)fn[FLUSH])(TRACK->object);
}

// Bytes taken, waiting for room while the stream plays; less than asked, or 0, while it is paused. Negative: failed.
// A pause that comes while a write waits for room, or before it, ends the write; with nothing taken yet, the player
// says -EWOULDBLOCK for that, which is 0 here, as the public player's write makes it too.
JNIEXPORT jint JNICALL Java_nl_stouthart_soplay_Direct_write(JNIEnv *env, jobject self, jlong handle, jobject buffer,
                                                              jint offset, jint length) {
  const uint8_t *bytes = (*env)->GetDirectBufferAddress(env, buffer);
  jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
  if (bytes == NULL || offset < 0 || length < 0 || (jlong)offset + length > capacity) return -1;
  ssize_t taken = ((write_t)fn[WRITE])(TRACK->object, bytes + offset, (size_t)length, true);
  return taken == -EWOULDBLOCK ? 0 : (jint)taken;
}

JNIEXPORT void JNICALL Java_nl_stouthart_soplay_Direct_close(JNIEnv *env, jobject self, jlong handle) {
  struct track *t = TRACK;
  ((void_t)fn[STOP])(t->object);
  ((ref_t)fn[DEC])(t->counted, t->object); // The last reference: the object closes its stream and frees itself
  free(t);
}
