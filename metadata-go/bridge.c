#include <jni.h>
#include <stdlib.h>
#include <string.h>

extern char *queryMetadata(char *input, int size);

JNIEXPORT jbyteArray JNICALL
Java_com_snaix_pikpak_library_metatube_NativeMetaTube_query(
        JNIEnv *env, jobject instance, jbyteArray request) {
    if (request == NULL) return NULL;
    jsize size = (*env)->GetArrayLength(env, request);
    if (size < 1 || size > 4096) return NULL;
    jbyte input[4096];
    (*env)->GetByteArrayRegion(env, request, 0, size, input);
    if ((*env)->ExceptionCheck(env)) return NULL;
    // Do not leave a VM array pinned while a provider is making a blocking request.
    char *data = queryMetadata((char *)input, size);
    if (data == NULL) return NULL;
    jsize length = (jsize)strlen(data);
    jbyteArray result = (*env)->NewByteArray(env, length);
    if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0, length, (const jbyte *)data);
    free(data);
    return result;
}
