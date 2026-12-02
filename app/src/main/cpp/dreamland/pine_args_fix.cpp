//
// Fixed replacement for Pine's native Pine.getArgsArm64 (pine core 0.2.9).
//
// Bug in upstream: Arm64Entry.getArgs() sizes the `stack` long[] as a byte-ish
// count (1 for `this` + 4/8 per parameter), while `typeWides` has one entry per
// parameter. The native loop runs `stack.length` times and reads `wides[i]`, so
// it reads past the end of `typeWides` on almost every hooked call. Usually that
// just reads a few bytes of the next heap object, but when the (freshly cloned)
// typeWides array is the last object in an ART region and the next region is
// protected, system_server dies with SIGSEGV (SEGV_ACCERR) in this loop.
//
// handleBridge() only ever reads stack[0 .. typeWides.length - 1], so clamping
// the loop to typeWides.length keeps every value it uses and never over-reads.
//
// We re-register just this one native method after register_Pine(), so the
// prebuilt libpine.a does not need to be rebuilt.
//

#include <jni.h>
#include <cstdint>
#include <cstdlib>
#include "pine_args_fix.h"

#if defined(__aarch64__)

namespace {
    // Must match pine::Extras (trampoline/extras.h): PACKED(4), layout hard-coded in trampolines.
    struct __attribute__((packed, aligned(4))) PineExtrasArm64 {
        volatile uint32_t lock_flag;
        void* r1;
        void* r2;
        void* r3;
        jdouble fps[8];
    };
    static_assert(sizeof(PineExtrasArm64) == 92, "Pine Extras layout mismatch");

    void Fixed_getArgsArm64(JNIEnv* env, jclass, jlong javaExtras, jlong sp, jbooleanArray typeWides,
                            jlongArray coreRegisters, jlongArray stack, jdoubleArray fpRegisters) {
        auto extras = reinterpret_cast<PineExtrasArm64*>(javaExtras);
        jint total = env->GetArrayLength(typeWides);
        jint crLength = env->GetArrayLength(coreRegisters);
        jint stackLength = env->GetArrayLength(stack);

        if (total != 0) {
            auto wides = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(typeWides, nullptr));
            if (crLength > 0) {
                auto array = static_cast<jlong*>(env->GetPrimitiveArrayCritical(coreRegisters, nullptr));
                do {
                    array[0] = reinterpret_cast<jlong>(extras->r1);
                    if (crLength == 1) break;
                    array[1] = reinterpret_cast<jlong>(extras->r2);
                    if (crLength == 2) break;
                    array[2] = reinterpret_cast<jlong>(extras->r3);
                    // x4-x7 are restored in Java
                } while (false);
                env->ReleasePrimitiveArrayCritical(coreRegisters, array, JNI_ABORT);
            }

            // The fix: never index wides[] past its end.
            jint n = stackLength < total ? stackLength : total;
            if (n > 0) {
                uintptr_t current_on_stack = static_cast<uintptr_t>(sp + 8 /*callee*/);
                auto array = static_cast<jlong*>(env->GetPrimitiveArrayCritical(stack, nullptr));
                for (jint i = 0; i < n; ++i) {
                    array[i] = *reinterpret_cast<jlong*>(current_on_stack);
                    current_on_stack += wides[i] == JNI_TRUE ? 8 : 4;
                }
                env->ReleasePrimitiveArrayCritical(stack, array, JNI_ABORT); // same modes as upstream
            }
            env->ReleasePrimitiveArrayCritical(typeWides, wides, 0);
        }

        // Restore floating point args (see canyie/pine#9).
        jint fpArrayLength = env->GetArrayLength(fpRegisters);
        if (fpArrayLength != 0) {
            env->SetDoubleArrayRegion(fpRegisters, 0, fpArrayLength, extras->fps);
        }
        // Allocated with malloc() in Extras::CloneAndUnlock(); trivial destructor.
        free(extras);
    }
}

bool register_PineArgsFix(JNIEnv* env, jclass Pine) {
    static const JNINativeMethod methods[] = {
            {"getArgsArm64", "(JJ[Z[J[J[D)V", (void*) Fixed_getArgsArm64}
    };
    return env->RegisterNatives(Pine, methods, 1) == JNI_OK;
}

#else

bool register_PineArgsFix(JNIEnv*, jclass) {
    return true; // Only the arm64 path has this bug.
}

#endif
