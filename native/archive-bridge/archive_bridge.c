/*
 * JNI entry points for dev.local.androidreader.library.NativeArchive.
 *
 * A reader is an open archive that is walked from front to back: ask for the next entry, then
 * either read its contents or move on. Only the RAR formats are enabled.
 *
 * Text crosses the boundary as bytes, never as Java strings made here: file and entry names are
 * not always valid in the encoding JNI strings require.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <archive.h>
#include <archive_entry.h>

#define EXPORT JNIEXPORT __attribute__((visibility("default")))
#define NAME(method) Java_dev_local_androidreader_library_NativeArchive_##method

#define FLAG_DIRECTORY 1
#define FLAG_ENCRYPTED 2

typedef struct {
  struct archive *archive;
  struct archive_entry *entry;
} reader;

static reader *from(jlong handle) { return (reader *)(intptr_t)handle; }

static jbyteArray bytes(JNIEnv *env, const char *text) {
  if (text == NULL) return NULL;
  jsize length = (jsize)strlen(text);
  jbyteArray array = (*env)->NewByteArray(env, length);
  if (array != NULL) (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *)text);
  return array;
}

/* Opens the archive at `path` (the bytes of its name, without a terminator). Returns 0 on failure. */
EXPORT jlong JNICALL NAME(nativeOpen)(JNIEnv *env, jclass clazz, jbyteArray path) {
  (void)clazz;
  jsize length = (*env)->GetArrayLength(env, path);
  char *name = malloc((size_t)length + 1);
  if (name == NULL) return 0;
  (*env)->GetByteArrayRegion(env, path, 0, length, (jbyte *)name);
  name[length] = '\0';

  reader *r = calloc(1, sizeof *r);
  struct archive *a = archive_read_new();
  if (r == NULL || a == NULL) {
    free(name);
    free(r);
    if (a != NULL) archive_read_free(a);
    return 0;
  }
  archive_read_support_format_rar(a);
  archive_read_support_format_rar5(a);
  int result = archive_read_open_filename(a, name, 64 * 1024);
  free(name);
  if (result != ARCHIVE_OK) {
    archive_read_free(a);
    free(r);
    return 0;
  }
  r->archive = a;
  return (jlong)(intptr_t)r;
}

/*
 * Moves to the next entry, skipping whatever is left of the current one. Returns 1 when there is
 * an entry, 0 at the end of the archive and -1 when the archive cannot be read any further.
 */
EXPORT jint JNICALL NAME(nativeNext)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env;
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL) return -1;
  r->entry = NULL;
  int result = archive_read_next_header(r->archive, &r->entry);
  if (result == ARCHIVE_EOF) return 0;
  /* A warning still leaves a usable entry. */
  if (result == ARCHIVE_OK || result == ARCHIVE_WARN) return 1;
  r->entry = NULL;
  return -1;
}

/* The current entry's name as bytes: UTF-8 when libarchive can supply that, else as stored. */
EXPORT jbyteArray JNICALL NAME(nativeEntryName)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL || r->entry == NULL) return NULL;
  const char *name = archive_entry_pathname_utf8(r->entry);
  if (name == NULL) name = archive_entry_pathname(r->entry);
  return bytes(env, name);
}

/* The current entry's unpacked size, or -1 if the archive does not say. */
EXPORT jlong JNICALL NAME(nativeEntrySize)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env;
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL || r->entry == NULL || !archive_entry_size_is_set(r->entry)) return -1;
  return (jlong)archive_entry_size(r->entry);
}

EXPORT jint JNICALL NAME(nativeEntryFlags)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env;
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL || r->entry == NULL) return 0;
  jint flags = 0;
  if (archive_entry_filetype(r->entry) == AE_IFDIR) flags |= FLAG_DIRECTORY;
  if (archive_entry_is_encrypted(r->entry)) flags |= FLAG_ENCRYPTED;
  return flags;
}

/* Whether the archive itself says it holds password-protected content: 1 yes, 0 no or not known. */
EXPORT jint JNICALL NAME(nativeHasEncryptedEntries)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env;
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL) return 0;
  return archive_read_has_encrypted_entries(r->archive) == 1 ? 1 : 0;
}

/*
 * Reads up to `length` bytes of the current entry's contents into `buffer`. Returns the number
 * read, 0 at the end of the entry, and -1 on an error.
 */
EXPORT jint JNICALL NAME(nativeRead)(JNIEnv *env, jclass clazz, jlong handle, jbyteArray buffer, jint length) {
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL || r->entry == NULL || length <= 0) return -1;
  jsize capacity = (*env)->GetArrayLength(env, buffer);
  if (length > capacity) length = capacity;
  jbyte *target = (*env)->GetByteArrayElements(env, buffer, NULL);
  if (target == NULL) return -1;
  la_ssize_t got = archive_read_data(r->archive, target, (size_t)length);
  (*env)->ReleaseByteArrayElements(env, buffer, target, got > 0 ? 0 : JNI_ABORT);
  if (got < 0) return -1;
  return (jint)got;
}

/* What went wrong last, as bytes; null if nothing is recorded. */
EXPORT jbyteArray JNICALL NAME(nativeError)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL) return NULL;
  return bytes(env, archive_error_string(r->archive));
}

EXPORT void JNICALL NAME(nativeClose)(JNIEnv *env, jclass clazz, jlong handle) {
  (void)env;
  (void)clazz;
  reader *r = from(handle);
  if (r == NULL) return;
  archive_read_free(r->archive);
  free(r);
}

/* The libarchive version the bridge was built with, for the diagnostic log. */
EXPORT jbyteArray JNICALL NAME(nativeVersion)(JNIEnv *env, jclass clazz) {
  (void)clazz;
  return bytes(env, archive_version_string());
}
