#include "occlusion.hpp"
#include <cassert>
#include <cstdio>
#include <random>

using namespace terrain::occlusion;
static const float model[] = {1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1};
static const float proj[] = {1,0,0,0,0,1,0,0,0,0,-1.0002f,-1,0,0,-.1f,0};
static const float offset[] = {-8,-8,-10};
using Data = std::vector<uint8_t>;

void face(Data &data, int x, int y, bool reverse = false, float delta = 0) {
    for (int j = 0; j < 4; ++j) {
        int i = reverse ? 3-j : j;
        float p[] = {x + float(i == 1 || i == 2) + delta, y + float(i >= 2), 0};
        size_t pos = data.size();
        data.resize(pos + 28);
        std::memcpy(&data[pos], p, sizeof(p));
    }
}
float area(const Panel &p) { return (p.x1-p.x0)*(p.y1-p.y0); }
static std::vector<VkMultiDrawIndexedInfoEXT> emitted;
static VKAPI_ATTR void VKAPI_CALL multi(VkCommandBuffer, uint32_t count, const VkMultiDrawIndexedInfoEXT *data,
        uint32_t n, uint32_t base, uint32_t stride, const int32_t *offsets) {
    assert(count <= 1024 && stride == sizeof(*data) && base == 23 && n == 1 && !offsets);
    emitted.insert(emitted.end(), data, data+count);
}
int main() {
    Coverage coverage;
    Data solid;
    for (int y=0; y<16; ++y)
        for (int x=0; x<16; ++x)
            face(solid,x,y);
    coverage.add(101, 256, solid.data());
    auto *piece = coverage.find(101,357);
    assert(piece && !coverage.find(101,358) && !coverage.find(100,128));
    assert(piece->surfaces.size() == 1 && area(piece->surfaces[0]) == 256);
    Panel rect=piece->surfaces[0];
    assert(rect.first==101 && rect.end==357 && rect.axis==2 && rect.sign==1);
    Shadows shadow{};
    assert(shadow.setup(model,proj,1920,1080));
    shadow.add(rect,offset,true);
    assert(shadow.n==1);
    float target[3]{};
    Piece box{0,1,{-3,-3,-20},{3,3,-18},{}};
    box.whole.init(box.low,box.high);
    Check check;
    check.build(shadow.regions[0]);
    assert(check.test<true>(box.whole.offset(target))==1);
    assert(check.test<false>(box.whole.offset(target)));
    target[2]=9;
    assert(check.test<true>(box.whole.offset(target)) != 1 && !check.test<false>(box.whole.offset(target)));
    target[2]=0;
    target[0]=14;
    assert(check.test<true>(box.whole.offset(target)) != 1 && !check.test<false>(box.whole.offset(target)));
    auto mirror=rect;
    mirror.sign=-1;
    shadow.clear();
    shadow.add(mirror,offset,true);
    assert(!shadow.n);
    shadow.add(mirror,offset,false);
    assert(shadow.n == 1);
    assert(!shadow.setup(model,model,1920,1080) && !shadow.n);
    assert(shadow.setup(model,proj,1920,1080));
    float shifted[3]={0,0,-.001f};
    shadow.add(rect,shifted,true);
    assert(!shadow.n);
    shadow.add(rect,offset,true);
    assert(shadow.setup(model,proj,1280,720) && !shadow.n);
    Sweep sweep;
    View view{&sweep,1,{}, {},1920,1080,true,true};
    std::memcpy(view.model, model, sizeof(model));
    std::memcpy(view.projection, proj, sizeof(proj));
    Job solidJob{&view,&coverage,8,{-8,-8,-10}};
    VkMultiDrawIndexedInfoEXT panel{0,6*256,8+4*101};
    solidJob.draw({},multi,&panel,1,23);
    assert(emitted.size()==1 && sweep.shadows.n==1);
    emitted.clear();
    Coverage foliage;
    Data quads;
    for (int i=0; i<PER*5; ++i) face(quads, i/PER % 2 == 0 ? 17 : 0, 0);
    foliage.add(5,PER*5,quads.data());
    Job alphaJob{&view,&foliage,64,{0,0,-20}};
    VkMultiDrawIndexedInfoEXT leaf{0,6*PER*5,64+4*5};
    view.write = false;
    alphaJob.draw({},multi,&leaf,1,23);
    assert(emitted.size()==3 && sweep.rejected==PER*2);
    for (int i=0;i<3;++i) {
        assert(emitted[i].vertexOffset==leaf.vertexOffset+8*i*PER);
        assert(emitted[i].indexCount==6*PER);
    }
    emitted.clear();
    // With the same geometry closer than the wall, the three outer
    // groups leave the viewport and the two inner groups are visible.
    alphaJob.origin[2] = -9;
    alphaJob.draw({},multi,&leaf,1,23);
    assert(emitted.size()==2);
    for (int i=0;i<2;++i) {
        assert(emitted[i].vertexOffset == leaf.vertexOffset + 4*(i*2+1)*PER);
        assert(emitted[i].indexCount == 6*PER);
    }
    emitted.clear();
    alphaJob.origin[2] = -20;
    std::vector<VkMultiDrawIndexedInfoEXT> over(1024,leaf);
    alphaJob.draw({},multi,over.data(),1024,23);
    assert(emitted.size()==over.size());
    for (const auto &r: emitted)
        assert(r.vertexOffset==leaf.vertexOffset && r.indexCount==leaf.indexCount);
    emitted.clear();
    // Only a fully submitted rectangle can act as an occluder.
    view.serial++;
    view.write=true;
    panel.indexCount-=6;
    solidJob.draw({},multi,&panel,1,23);
    assert(sweep.shadows.n==0);
    view.write=false;
    emitted.clear();
    alphaJob.draw({},multi,&leaf,1,23);
    assert(emitted.size()==1 && emitted[0].indexCount==leaf.indexCount);
    // A change of pass or projection invalidates old blockers.
    view.write=true;
    panel.indexCount+=6;
    solidJob.draw({},multi,&panel,1,23);
    assert(sweep.shadows.n==1);
    view.write=false;
    view.projection[0]=.95f;
    emitted.clear();
    alphaJob.draw({},multi,&leaf,1,23);
    assert(sweep.shadows.n==0 && emitted.size()==1 && emitted[0].indexCount==leaf.indexCount);
    view.projection[0]=1;
    view.write=true;
    solidJob.draw({},multi,&panel,1,23);
    assert(sweep.shadows.n==1);
    view.write=false;
    emitted.clear();
    view.serial++;
    alphaJob.draw({},multi,&leaf,1,23);
    assert(emitted.size()==1 && emitted[0].indexCount==leaf.indexCount);
    coverage.add(163, 1, solid.data());
    assert(!coverage.find(101,357) && !coverage.panels);
    coverage.add(101,256,solid.data(),false);
    assert(coverage.find(101,357) && !coverage.panels);
    coverage.add(102,1,nullptr);
    assert(!coverage.find(101,357));
    Data broken;
    for(int y=0;y<4;++y) for(int x=0;x<4;++x)
        face(broken,x,y,false,x==3 ? .00001f : 0);
    coverage.add(101,16,broken.data());
    assert(!coverage.panels);
    std::mt19937 random(12);
    for(int i=0; i<5000; ++i) {
        Data walls;
        bool cells[16][16]{};
        for(int y=0;y<16;++y) for(int x=0;x<16;++x) {
            if (random()%13==0) continue;
            cells[y][x]=true;
            face(walls,x,y);
        }
        coverage.add(80,int(walls.size()/112),walls.data());
        for(const auto &r:coverage.pieces.front().surfaces) {
            for (int x=int(r.x0); x<r.x1; ++x)
                for (int y=int(r.y0); y<r.y1; ++y) assert(cells[y][x]);
        }
    }
    // Independent double-precision reference. A rejected box must be
    // wholly on one side of the screen, or every corner must be behind
    // the wall with its line of sight intersecting the wall's interior.
    uint32_t hidden=0, visible=0, partial=0, outside=0;
    auto sample = [&](float range) {
        return (float(random() % 100000) / 50000.f - 1.f) * range;
    };
    for(int i=0;i<512;++i) {
        float viewMatrix[16];
        std::memcpy(viewMatrix,model,sizeof(viewMatrix));
        float angle=sample(.58f);
        viewMatrix[0]=viewMatrix[10]=std::cos(angle);
        viewMatrix[2]=std::sin(angle);
        viewMatrix[8]=-viewMatrix[2];
        float clip[16];
        std::memcpy(clip,proj,sizeof(clip));
        clip[0]=.75f+sample(.25f);
        clip[5]=1.1f+sample(.4f);
        Shadows volume{};
        assert(volume.setup(viewMatrix,clip,1920,1080));
        volume.add(rect,offset,true);
        assert(volume.n==1);
        Check planes, screen;
        planes.build(volume.regions[0]);
        screen.frustum(volume.clip);
        for(int k=0;k<256;++k) {
            Box b{{sample(50),sample(50),sample(45)-28},{.02f+std::abs(sample(4)),
                    .02f+std::abs(sample(4)),.02f+std::abs(sample(4))}};
            bool rear = planes.test<false>(b);
            int region = planes.test<true>(b);
            assert(rear==(region==1));
            bool off=screen.classify(b)<0;
            unsigned all=15;
            for(int j=0;j<8;++j) {
                double x=b.center[0]+(j&1?1.:-1.)*b.extent[0];
                double y=b.center[1]+(j&2?1.:-1.)*b.extent[1];
                double z=b.center[2]+(j&4?1.:-1.)*b.extent[2];
                if(rear) assert(z < -10 && std::abs(x)*10 < -8*z && std::abs(y)*10 < -8*z);
                double w=-(x*viewMatrix[2]+z*viewMatrix[10]);
                double cx=clip[0]*(x*viewMatrix[0]+z*viewMatrix[8]);
                double cy=y*clip[5];
                unsigned bits=(cx < -1.005*w ? 1:0) | (cx > 1.005*w ? 2:0) |
                              (cy < -1.005*w ? 4:0) | (cy > 1.005*w ? 8:0);
                all &= bits;
            }
            if(off) { assert(all); ++outside; }
            if(rear) ++hidden;
            else if(region==0) ++partial;
            else ++visible;
        }
    }
    assert(hidden>5000 && visible>5000 && partial>5000 && outside>5000);
    std::printf("PASS 5000 perforated surfaces, 131072 view tests (%u hidden, %u outside), "
                "splits, page replacement and capacity fallback\n",hidden,outside);
}
