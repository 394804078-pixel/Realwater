#version 150

in vec3 viewPos;
in vec3 normal;
in float spray;
out vec4 result;

uniform vec2 Pixel;
uniform sampler2D OpaqueColor;
uniform sampler2D OpaqueDepth;
uniform sampler2D Thickness;
uniform sampler2D ExitSurface;
uniform usamplerBuffer Terrain;
uniform sampler2D Atlas;
uniform mat4 View;
uniform mat4 Proj;
uniform vec3 Origin;
uniform vec3 Sky;
uniform vec3 Sun;
uniform vec2 Light;
uniform float Radius;

const float IOR=1.333;
const vec3 bounds=vec3(32,24,32);
float sat(float v){return clamp(v,0.,1.);}
vec3 linear(vec3 c){return c*c;}
vec2 unpackUV(uint word){return vec2(word&65535u,word>>16u)/65535.;}
float receiver(vec2 p) {
    float d=textureLod(OpaqueDepth,p,0.).r;
    return Proj[3][2]/(2.*d-1.+Proj[2][2]);
}
vec2 screen(vec3 p) {
    vec4 h=Proj*vec4(p,1.);
    return .5+.5*h.xy/max(.001,h.w);
}
float border(vec2 p) {
    vec2 b=min(p,1.-p);
    return smoothstep(.002,.026,min(b.x,b.y));
}
float fresnel(float c, float eta) {
    // Exact non-polarised dielectric Fresnel, eta = n1 / n2.
    float d=1.-eta*eta*(1.-c*c);
    if(d<=0.) return 1.;
    float b=sqrt(d);
    float s=(eta*c-b)/(eta*c+b);
    float p=(eta*b-c)/(eta*b+c);
    return .5*(s*s+p*p);
}
float sunVisibility(){
    return smoothstep(-.06,.18,Sun.y)*(1.-Light.y);
}

// Radiance for rays that leave the local volume. Keep the specular lobe
// separate from the daylight dome so reflected blocks also occlude the sun.
vec3 environment(vec3 dir) {
    float daylight=Light.x;
    vec3 upper=mix(Sky,vec3(.88,.94,1.)*daylight,.36);
    vec3 horizon=mix(Sky,vec3(.96,.98,1.)*daylight,.72);
    vec3 sky=mix(horizon,upper,smoothstep(.05,.82,dir.y));
    vec3 land=vec3(.16,.19,.105)*daylight;
    return linear(mix(land,sky,smoothstep(-.072,.05,dir.y)));
}
float specular(vec3 dir,float blur) {
    float c=sat(dot(dir,Sun));
    // Convolve the small sun disk with the normal footprint of the pixel.
    float variance=.00062+min(.006,blur*.061);
    return sunVisibility()*(.032/variance*exp((c-1.)/variance)+1.1*pow(c,84.));
}

struct Hit { vec3 rgb; float t; };

vec3 faceColor(uvec4 block,vec3 xyz,vec3 dir,vec3 axis,float dist,out float alpha){
    vec2 uv=axis.y>.5 ? xyz.xz : vec2(axis.x>.5?xyz.z:xyz.x,-xyz.y);
    vec2 coord=mix(unpackUV(block.y),unpackUV(block.z),clamp(fract(uv),.013,.987));
    vec4 texel=textureLod(Atlas,coord,clamp(.13*dist-.6,0.,2.));
    alpha=texel.a;
    vec3 tint=vec3((block.x>>16u)&255u,(block.x>>8u)&255u,block.x&255u)/255.;
    float shade=dot(axis,vec3(.64,dir.y<0.?1.:.52,.78));
    vec3 c=texel.rgb*tint*shade*Light.x;

    // Recover the exact lighting and face texture when the same point
    // is visible in the camera. Reject nearer objects at disocclusions.
    vec3 projected=mat3(View)*(xyz+Origin);
    vec2 screenUV=screen(projected);
    float weight=border(screenUV);
    if(weight>0. && projected.z<-.05) {
        float error=abs(receiver(screenUV)+projected.z);
        float tol=.019-.003*projected.z;
        weight*=1.-smoothstep(tol,3.2*tol,error);
        vec2 r=Pixel*clamp(.55+dist*.82,.55,2.);
        vec3 image=textureLod(OpaqueColor,screenUV,0.).rgb;
        vec3 blur=textureLod(OpaqueColor,screenUV+r,0.).rgb
                 +textureLod(OpaqueColor,screenUV-r,0.).rgb
                 +textureLod(OpaqueColor,screenUV+vec2(r.x,-r.y),0.).rgb
                 +textureLod(OpaqueColor,screenUV+vec2(-r.x,r.y),0.).rgb;
        c=mix(c,image*.36+blur*.16,weight);
    }
    return linear(c);
}

// DDA traversal in local block coordinates. A cutout glass face lets the ray
// continue through a clear texel, even if the far pane is outside the frame.
Hit trace(vec3 x,vec3 dir,int budget) {
    vec3 stepDir=sign(dir);
    vec3 delta=min(vec3(1.e5),1./max(abs(dir),vec3(.000001)));
    vec3 cell=floor(x);
    vec3 next=(.5+stepDir*(cell+.5-x))*delta;
    vec3 axis=vec3(0.,1.,0.);
    float t=0.;
    for(int i=0;i<budget;i++){
        if(any(lessThan(cell,vec3(0.))) || any(greaterThanEqual(cell,bounds))) break;
        int index=int(dot(cell,vec3(1.,32.,768.)));
        uvec4 block=texelFetch(Terrain,index);
        // At glass-contact surfaces the reconstructed meniscus extends
        // a few mm into the pane. The camera sees that pane in the cutout
        // pass already. Only intersect glass when crossing its actual face.
        if((block.x&0x01000000u)!=0u && (i!=0 || (block.x&0x02000000u)==0u)) {
            float contact=t;
            vec3 q=x+dir*t;
            if(i==0){
                vec3 gap=.5-abs(fract(q)-.5);
                axis=vec3(lessThanEqual(gap,vec3(min(gap.x,min(gap.y,gap.z)))));
            }
            bool valid=true;
            // Use the collision subcells at doors and fences.
            if(block.w!=0x07ffffffu){
                float end=min(next.x,min(next.y,next.z));
                valid=false;
                for(int j=0;j<6;++j) {
                    vec3 local=clamp(3.*(q-cell+dir*.0003),0.,2.9999);
                    int bit=int(dot(floor(local),vec3(1.,3.,9.)));
                    if((block.w&(1u<<bit))!=0u){valid=true;break;}
                    vec3 sub=(.5+stepDir*(.5-fract(local)))*delta/3.;
                    contact+=min(sub.x,min(sub.y,sub.z))+.0003;
                    if(contact>=end) break;
                    q=x+dir*contact;
                }
            }
            if(valid){
                float alpha;
                vec3 rgb=faceColor(block,q,dir,axis,contact,alpha);
                if(alpha>.49 || (block.x&0x02000000u)==0u && alpha>.13)
                    return Hit(rgb,contact);
            }
        }
        t=min(next.x,min(next.y,next.z));
        axis=vec3(lessThanEqual(next,vec3(t)));
        next+=axis*delta;
        cell+=axis*stepDir;
    }
    vec3 distant=environment(dir);
    vec3 beyond=mat3(View)*(x+Origin+dir*60.);
    vec2 farUV=screen(beyond);
    if(beyond.z<-.1 && border(farUV)>.0 && receiver(farUV)>16.){
        vec3 distantColor=textureLod(OpaqueColor,farUV,0.).rgb;
        distant=mix(distant,linear(distantColor),border(farUV)*.8);
    }
    return Hit(distant,100.);
}

// The projected normal and depth of the second boundary estimate the exit
// plane. A second lookup at the bent point corrects oblique sheets. Ignore
// unrelated background layers near silhouettes and use the local curvature.
vec4 farSide(vec2 uv,vec3 p,vec3 eye,vec3 n,vec3 ray,float path){
    vec4 b=textureLod(ExitSurface,uv,0.);
    vec3 ball=reflect(n,ray);
    float z=-p.z;
    float span=(b.w-z)/max(.05,eye.z);
    float valid=smoothstep(.35,.92,dot(b.xyz,b.xyz))*step(.0001,span);
    float scale=max(path,Radius);
    valid*=1.-smoothstep(1.9*scale+.08,4.*scale+.2,span);
    vec3 normalB=mix(ball,b.xyz,valid);
    float t=mix(scale,span,valid)*clamp(dot(-eye,normalB)/max(.18,dot(ray,normalB)),.22,1.85);
    vec2 uv1=screen(p+ray*t);
    vec4 c=textureLod(ExitSurface,uv1,0.);
    float t1=(c.w-z)/max(.05,-ray.z);
    float usable=border(uv1)*smoothstep(.35,.9,dot(c.xyz,c.xyz))*smoothstep(.02,.32,-ray.z);
    usable*=1.-smoothstep(.3*scale+.04,1.2*scale+.08,abs(t1-t));
    usable*=smoothstep(.0,.1,dot(c.xyz,ray))*step(.0001,t1);
    vec3 outN=mix(normalB,c.xyz,usable);
    outN=mix(ball,outN,smoothstep(.01,.18,dot(outN,ray)));
    return vec4(normalize(outN),max(.12*Radius,mix(t,t1,usable)));
}

void main(){
    vec2 uv=gl_FragCoord.xy*Pixel;
    vec2 lengths=textureLod(Thickness,uv,0.).rg;
    mat3 toWorld=transpose(mat3(View));
    vec3 world=toWorld*viewPos-Origin;
    vec3 eye=normalize(-viewPos);
    vec3 n=normalize(normal);
    if(dot(eye,n)<0.) n=-n;
    vec3 normalW=toWorld*n;
    float footprint=dot(fwidth(n),fwidth(n));
    float cosI=sat(dot(eye,n));
    float path=clamp(lengths.x/max(.06,eye.z),.16*Radius,12.);
    float aerated=sat(spray);
    float folds=smoothstep(.9,4.5,lengths.y);

    // Evaluate both sides in view space. All terrain traversal is in blocks.
    bool inside=!gl_FrontFacing;
    float eta=inside?IOR:1./IOR;
    vec3 mirrorRay=toWorld*reflect(-eye,n);
    float F=fresnel(cosI,eta);
    Hit reflection=trace(world+.007*normalW,mirrorRay,23);
    vec3 mirror=reflection.rgb*.67;
    if(reflection.t>90.) {
        mirror=reflection.rgb*(1.72/(1.+.72*F));
        mirror+=vec3(1.,.978,.91)*specular(mirrorRay,footprint);
    }
    vec3 ray=refract(-eye,n,eta);
    vec3 radiance=mirror;
    if(F<.9999) {
        vec3 bodyDir=toWorld*ray;
        Hit through=trace(world+.002*bodyDir,bodyDir,inside?20:12);
        vec4 back=farSide(uv,viewPos,eye,n,ray,path);
        float air=inside ? 0. : smoothstep(.012,.135,through.t-back.w);
        float thickness=mix(through.t,back.w,air);
        if(inside) thickness=length(viewPos);
        vec3 transmitted=through.rgb;
        if(air>.001){
            // A ray that can no longer escape is totally internally reflected.
            float internal=fresnel(sat(dot(back.xyz,ray)),IOR);
            vec3 outRay=refract(ray,-back.xyz,IOR);
            bool tir=internal>.9999;
            vec3 exitDir=toWorld*(tir ? reflect(ray,back.xyz) : outRay);
            Hit farHit=trace(world+bodyDir*back.w+exitDir*.005,exitDir,22);
            vec3 remote=farHit.rgb;
            if(farHit.t>90.) {
                remote=mix(remote,linear(Sky),.38*smoothstep(.0,.25,exitDir.y))*.64;
                remote+=vec3(1.,.98,.94)*specular(exitDir,footprint)*.6;
            }
            if(tir) {
                remote*=.32;
                thickness+=min(path,1.8);
            } else {
                vec3 bounce=environment(toWorld*reflect(ray,back.xyz));
                remote=mix(remote,bounce,internal);
            }
            transmitted=mix(transmitted,remote,air);
        }
        thickness=clamp(thickness+.65*folds*path,0.,12.);
        // Weak spectral attenuation in a clear pool. Microbubbles mostly
        // affect aerated crests, overlapping jets and the roots of splashes.
        vec3 extinction=vec3(.305,.179,.132);
        vec3 attenuation=exp(-extinction*thickness);
        vec3 diffuse=linear(vec3(.092,.247,.263)*Light.x);
        // The wet bed darkens slightly under a thin sheet. Preserve the
        // local ground colour and the brighter Fresnel rim at grazing angles.
        float bed=(1.-air)*smoothstep(.28,.85,normalW.y)*smoothstep(.002,.043,thickness);
        transmitted*=mix(vec3(1.),vec3(.815,.89,.936),bed);
        vec3 trans=mix(diffuse,transmitted,attenuation);
        float entrained=(.47*folds+.32*aerated)*(.18+.82*smoothstep(.01,.48,path));
        vec3 haze=linear(vec3(.625,.65,.635)*Light.x);
        float rim=(1.-smoothstep(.06,.36,cosI))*(1.-smoothstep(.02,.13,path));
        trans*=mix(1.,.28,rim);
        trans=mix(trans,haze,1.-exp(-entrained));
        radiance=mix(trans,mirror,F);
    }
    // Air scattering on the interface, with a clear core in thin droplets.
    float white=smoothstep(.12,.59,aerated)*(.28+.72*smoothstep(.012,.21,path));
    float crest=smoothstep(.19,.50,aerated)*smoothstep(.015,.16,sqrt(footprint));
    float coverage=sat(.43*white+.14*crest+.08*folds*smoothstep(.11,.35,aerated));
    float shade=.72+.17*sat(normalW.y)+.11*sunVisibility()*sat(dot(normalW,Sun));
    vec3 foam=linear(vec3(.975,.993,1.)*Light.x*shade);
    radiance=mix(radiance,max(radiance,foam),coverage*(1.-.73*F));
    vec3 overflow=max(radiance-.79,vec3(0.));
    radiance=min(radiance,vec3(.79))+.21*(1.-exp(-4.762*overflow));
    result=vec4(sqrt(max(radiance,vec3(0.))),1.);
}
