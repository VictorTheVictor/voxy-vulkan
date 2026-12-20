#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable
#define VISIBILITY_ACCESS

#define SECTION_METADATA_BUFFER_BINDING 1
#define VISIBILITY_BUFFER_BINDING 2
#define INDIRECT_SECTION_LOOKUP_BINDING 3

#import <voxy:lod/section.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:util/depthutils.glsl>

flat out uint id;
flat out uint value;


#ifdef TAA
vec2 getTAA();
#endif

void main() {
    uint sid = indirectLookup[gl_InstanceID];

    SectionMeta section = sectionData[sid];

    uint detail = extractDetail(section);
    ivec3 ipos = extractPosition(section);
    ivec3 aabbOffset = extractAABBOffset(section);
    ivec3 size = extractAABBSize(section);

    //Transform ipos with respect to the vertex corner
    ivec3 pos = (((ipos<<detail)-baseSectionPos)<<5);

    //TODO maybe make the size expansion 0.5 (or maybe get rid of it all together?)
    const float EXPANSION = 1.0f;


    vec3 offset = aabbOffset-EXPANSION;
    offset += vec3(gl_VertexID&1, (gl_VertexID>>2)&1, (gl_VertexID>>1)&1)*(size+2*EXPANSION);

    gl_Position = MVP * vec4(vec3(pos)+offset*(1<<detail),1);

    //Bring closer to camera
    gl_Position.z += (CLOSER_SIGN*0.000001f) * gl_Position.w;

    //The camera is in (or within the near plane of) this box: its faces are behind the camera, clipped by the near
    // plane, or seen from inside and back-face culled, so the box drew nothing and the section counted as hidden; up
    // close the terrain around the camera vanished. Such a box is always visible: draw it as a screen-wide quad at
    // the near end of the depth range instead.
    {
        const float CAMERA_MARGIN = 4.0f;
        vec3 boxMin = vec3(pos)+(aabbOffset-EXPANSION)*(1<<detail);
        vec3 boxMax = boxMin+(size+2*EXPANSION)*(1<<detail);
        if (all(greaterThan(cameraSubPos, boxMin-CAMERA_MARGIN)) && all(lessThan(cameraSubPos, boxMax+CAMERA_MARGIN))) {
            //Corners fold onto a screen square: the top and bottom faces cover it with opposite windings, so one of
            // them survives back-face culling
            vec2 corner = vec2(gl_VertexID&1, (gl_VertexID>>1)&1)*2.0f-1.0f;
            gl_Position = vec4(corner, SCREEN2NDC_DEPTH(mix(NEAR, FAR, 0.0001f)), 1.0f);
        }
    }

    #ifdef TAA
    gl_Position.xy += getTAA()*gl_Position.w;//Apply TAA if we have it
    #endif

    //Write to the section id, to track temporal over time (litterally just need a single bit, 1 fking bit, but no)
    id = sid;

    //Me when data race condition between visibilityData in the vert shader and frag shader
    uint previous = visibilityData[sid]&0x7fffffffu;
    bool wasVisibleLastFrame = previous==(frameId-1);
    value = (frameId&0x7fffffffu)|(uint(wasVisibleLastFrame)<<31);//Encode if it was visible last frame
}


//Undefine depth stuff
#import <voxy:util/depthutils.glsl>
