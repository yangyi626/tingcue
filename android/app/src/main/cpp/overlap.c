// SPDX-License-Identifier: AGPL-3.0-only
#include <jni.h>
#include "onnxruntime_c_api.h"

// One immutable session for the process lifetime, like the existing voice encoder.
// The class initializer is synchronized by the JVM. No microphone data is retained.
static const OrtApi *api;
static OrtEnv *environment;
static OrtSession *session;
#define TRY(call) do { status = api->call; if (status) goto cleanup; } while (0)

JNIEXPORT jboolean JNICALL
Java_io_tingcue_lite_OverlapRuntime_loadModel(JNIEnv *env, jobject self, jbyteArray bytes) {
    (void) self;
    if (session) return JNI_TRUE;
    api = OrtGetApiBase()->GetApi(ORT_API_VERSION);
    if (!api || !bytes) return JNI_FALSE;
    OrtStatus *status = NULL;
    OrtSessionOptions *options = NULL;
    jsize size = (*env)->GetArrayLength(env, bytes);
    jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
    if (!data) return JNI_FALSE;
    TRY(CreateEnv(ORT_LOGGING_LEVEL_ERROR, "Overlap", &environment));
    TRY(CreateSessionOptions(&options));
    TRY(SetIntraOpNumThreads(options, 1));
    TRY(SetInterOpNumThreads(options, 1));
    TRY(CreateSessionFromArray(environment, data, size, options, &session));
cleanup:
    (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
    if (options) api->ReleaseSessionOptions(options);
    if (status) {
        api->ReleaseStatus(status);
        if (environment) api->ReleaseEnv(environment);
        environment = NULL;
        session = NULL;
    }
    return session ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_io_tingcue_lite_OverlapRuntime_predict(JNIEnv *env, jobject self, jfloatArray wave) {
    (void) self;
    if (!session || !wave) return NULL;
    jsize count = (*env)->GetArrayLength(env, wave);
    if (count < 16000 || count > 160000) return NULL;
    const int64_t dims[] = {1, 1, count};
    const char *inputs[] = {"input_values"};
    const char *outputs[] = {"logits"};
    OrtMemoryInfo *info = NULL;
    OrtTensorTypeAndShapeInfo *shape = NULL;
    OrtValue *input = NULL, *output = NULL;
    OrtStatus *status = NULL;
    ONNXTensorElementDataType type;
    size_t elements = 0;
    void *data = NULL;
    jfloatArray result = NULL;
    jfloat *samples = (*env)->GetFloatArrayElements(env, wave, NULL);
    if (!samples) return NULL;
    TRY(CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &info));
    TRY(CreateTensorWithDataAsOrtValue(info, samples, count * sizeof(float), dims, 3,
                                      ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &input));
    TRY(Run(session, NULL, inputs, (const OrtValue *const *)&input, 1, outputs, 1, &output));
    TRY(GetTensorTypeAndShape(output, &shape));
    TRY(GetTensorElementType(shape, &type));
    TRY(GetTensorShapeElementCount(shape, &elements));
    if (type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || !elements || elements > 7000 || elements % 7)
        goto cleanup;
    TRY(GetTensorMutableData(output, &data));
    result = (*env)->NewFloatArray(env, (jsize)elements);
    if (result) (*env)->SetFloatArrayRegion(env, result, 0, (jsize)elements, data);
cleanup:
    if (status) api->ReleaseStatus(status);
    if (shape) api->ReleaseTensorTypeAndShapeInfo(shape);
    if (output) api->ReleaseValue(output);
    if (input) api->ReleaseValue(input);
    if (info) api->ReleaseMemoryInfo(info);
    (*env)->ReleaseFloatArrayElements(env, wave, samples, JNI_ABORT);
    return result;
}
