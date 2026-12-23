package dev.stillwater.liquid;

/** Units are blocks, seconds and particles. All commands run on the engine's owning thread. */
interface LiquidEngine {
    int size();
    int escaped();
    void terrain(int[] masks);
    int fill(float x,float y,float z,float width,float height,float length);
    int jet(float x,float y,float z,int count,float flux);
    int drain(float x,float y,float z,float radius);
    void burst(float x,float y,float z,float strength,float radius);
    void displace(float x,float y,float z,float rx,float ry,float rz,float dx,float dy,float dz);
    void step();
}
