// JNI bridge between Clayra (com.triposr.mobile.NativeMesh) and meshoptimizer.
// The Kotlin side passes copies it owns; this code updates them in place and returns counts.
#include <jni.h>

#include <new>

#include "meshoptimizer.h"

extern "C" {

JNIEXPORT jint JNICALL Java_com_triposr_mobile_NativeMesh_version(JNIEnv*, jclass) {
    return MESHOPTIMIZER_VERSION;
}

// QEM simplification (meshopt_simplifyWithUpdate): [indices] (3 per triangle), [positions] (xyz per
// vertex) and [attributes] (attributeCount floats per vertex, may be null) are updated in place.
// Returns the new index count, or -1 on bad input, -2 when native memory ran out.
// [resultError] (may be null) gets the error reached, relative to the mesh extents.
JNIEXPORT jint JNICALL Java_com_triposr_mobile_NativeMesh_simplify(
        JNIEnv* env, jclass, jintArray indices, jfloatArray positions, jfloatArray attributes,
        jfloatArray weights, jint targetIndexCount, jfloat targetError, jint options, jfloatArray resultError) {
    if (!indices || !positions) return -1;
    const jsize ni = env->GetArrayLength(indices);
    const jsize np = env->GetArrayLength(positions);
    if (ni % 3 != 0 || np % 3 != 0 || np == 0 || targetIndexCount < 0) return -1;
    const size_t vertexCount = static_cast<size_t>(np) / 3;
    size_t attributeCount = 0;
    if (attributes && weights) {
        const jsize na = env->GetArrayLength(attributes);
        attributeCount = static_cast<size_t>(env->GetArrayLength(weights));
        if (attributeCount == 0 || attributeCount > 32 || static_cast<size_t>(na) != attributeCount * vertexCount) return -1;
    }

    jint* idx = env->GetIntArrayElements(indices, nullptr);
    if (!idx) return -2;
    // Every index must point at a vertex: meshoptimizer does not check.
    for (jsize i = 0; i < ni; i++) {
        if (idx[i] < 0 || static_cast<size_t>(idx[i]) >= vertexCount) {
            env->ReleaseIntArrayElements(indices, idx, JNI_ABORT);
            return -1;
        }
    }
    jfloat* pos = env->GetFloatArrayElements(positions, nullptr);
    jfloat* attr = attributeCount ? env->GetFloatArrayElements(attributes, nullptr) : nullptr;
    jfloat* w = attributeCount ? env->GetFloatArrayElements(weights, nullptr) : nullptr;
    if (!pos || (attributeCount && (!attr || !w))) {
        if (pos) env->ReleaseFloatArrayElements(positions, pos, JNI_ABORT);
        if (attr) env->ReleaseFloatArrayElements(attributes, attr, JNI_ABORT);
        if (w) env->ReleaseFloatArrayElements(weights, w, JNI_ABORT);
        env->ReleaseIntArrayElements(indices, idx, JNI_ABORT);
        return -2;
    }

    jint result;
    float error = 0.f;
    try {
        static_assert(sizeof(jint) == sizeof(unsigned int), "index size");
        size_t n = meshopt_simplifyWithUpdate(
            reinterpret_cast<unsigned int*>(idx), static_cast<size_t>(ni), pos, vertexCount, sizeof(float) * 3,
            attr, sizeof(float) * attributeCount, w, attributeCount, nullptr,
            static_cast<size_t>(targetIndexCount), targetError, static_cast<unsigned int>(options), &error);
        result = static_cast<jint>(n);
    } catch (const std::bad_alloc&) {
        result = -2;
    } catch (...) {
        result = -1;
    }

    const jint mode = result >= 0 ? 0 : JNI_ABORT;
    if (w) env->ReleaseFloatArrayElements(weights, w, JNI_ABORT);
    if (attr) env->ReleaseFloatArrayElements(attributes, attr, mode);
    env->ReleaseFloatArrayElements(positions, pos, mode);
    env->ReleaseIntArrayElements(indices, idx, mode);
    if (result >= 0 && resultError && env->GetArrayLength(resultError) > 0) env->SetFloatArrayRegion(resultError, 0, 1, &error);
    return result;
}

}  // extern "C"
