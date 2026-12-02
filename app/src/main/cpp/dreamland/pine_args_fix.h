#ifndef DREAMLAND_PINE_ARGS_FIX_H
#define DREAMLAND_PINE_ARGS_FIX_H

#include <jni.h>

// Re-registers top.canyie.pine.Pine.getArgsArm64 with a version that does not
// read past the end of typeWides. Call after register_Pine().
bool register_PineArgsFix(JNIEnv* env, jclass Pine);

#endif //DREAMLAND_PINE_ARGS_FIX_H
