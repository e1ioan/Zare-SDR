// Host-only AAudio stand-in: tests real JNI/DSP/copies, never Android playback.
#pragma once
#include <cstdint>
using aaudio_result_t=int32_t;
using aaudio_data_callback_result_t=int32_t;
inline int hostOpenFailures=0,hostOpens=0,hostCloses=0,hostRate=48000;
struct AAudioStream {};
struct AAudioStreamBuilder {};
constexpr int AAUDIO_OK=0,AAUDIO_CALLBACK_RESULT_STOP=1,AAUDIO_CALLBACK_RESULT_CONTINUE=0;
constexpr int AAUDIO_DIRECTION_OUTPUT=0,AAUDIO_FORMAT_PCM_FLOAT=2,AAUDIO_SHARING_MODE_SHARED=1,AAUDIO_PERFORMANCE_MODE_LOW_LATENCY=1;
inline const char* AAudio_convertResultToText(int){return "Host AAudio stub";}
inline int AAudio_createStreamBuilder(AAudioStreamBuilder** p){*p=new AAudioStreamBuilder;return 0;}
inline int AAudioStreamBuilder_delete(AAudioStreamBuilder* p){delete p;return 0;}
#define HOST_SETTER(name) inline void name(AAudioStreamBuilder*,int){}
HOST_SETTER(AAudioStreamBuilder_setDirection)
HOST_SETTER(AAudioStreamBuilder_setFormat)
HOST_SETTER(AAudioStreamBuilder_setChannelCount)
HOST_SETTER(AAudioStreamBuilder_setSharingMode)
HOST_SETTER(AAudioStreamBuilder_setPerformanceMode)
#undef HOST_SETTER
template<class T> inline void AAudioStreamBuilder_setDataCallback(AAudioStreamBuilder*,T,void*){}
template<class T> inline void AAudioStreamBuilder_setErrorCallback(AAudioStreamBuilder*,T,void*){}
inline int AAudioStreamBuilder_openStream(AAudioStreamBuilder*,AAudioStream** p){if(hostOpenFailures>0){--hostOpenFailures;*p=nullptr;return -1;}++hostOpens;*p=new AAudioStream;return 0;}
inline int AAudioStream_getSampleRate(AAudioStream*){return hostRate;}
inline int AAudioStream_getChannelCount(AAudioStream*){return 1;}
inline int AAudioStream_getFormat(AAudioStream*){return AAUDIO_FORMAT_PCM_FLOAT;}
inline int AAudioStream_getFramesPerBurst(AAudioStream*){return 192;}
inline int AAudioStream_getXRunCount(AAudioStream*){return 0;}
inline int AAudioStream_setBufferSizeInFrames(AAudioStream*,int){return 0;}
inline int AAudioStream_requestStart(AAudioStream*){return 0;}
inline int AAudioStream_requestStop(AAudioStream*){return 0;}
inline int AAudioStream_close(AAudioStream* p){++hostCloses;delete p;return 0;}
