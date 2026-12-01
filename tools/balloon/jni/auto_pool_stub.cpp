// Test-only real-JNI adapter around the production pool route.
#include "../../../app/src/main/cpp/wenet_pool_route_jni.cpp"
sdr::IqPool& wp1IqPool(jlong h){return *reinterpret_cast<sdr::IqPool*>(h);}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_WenetPoolNative_testPool(JNIEnv*,jclass){return reinterpret_cast<jlong>(new sdr::IqPool({16,16384,2,1}));}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_WenetPoolNative_testPush(JNIEnv* env,jclass,jlong h,jlong consumer,jbyteArray data,jint count,jlong first){
    guarded(env,[&]{
        capacity(env,data,count*4);std::array<uint8_t,16384> bytes{};
        env->GetByteArrayRegion(data,0,count*4,reinterpret_cast<jbyte*>(bytes.data()));
        auto& r=route(consumer);const auto seq=r.consumer->outputSignal().sequence();
        if(wp1IqPool(h).pushCs16(bytes.data(),count*4,count,{uint64_t(first),2000000,434000000,1,false})!=sdr::IqPool::Push::Published)throw std::runtime_error("test push failed");
        const auto end=std::chrono::steady_clock::now()+std::chrono::seconds(3);
        while(true){
            const auto p=r.consumer->progress();if(p && p->through>=uint64_t(first+count))break;
            if(std::chrono::steady_clock::now()>end)throw std::runtime_error("test progress timeout");
            r.consumer->outputSignal().wait(seq,1000);
        }
        return true;
    });
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_WenetPoolNative_testClose(JNIEnv*,jclass,jlong h){auto* p=reinterpret_cast<sdr::IqPool*>(h);p->stop(std::chrono::seconds(2));delete p;}
