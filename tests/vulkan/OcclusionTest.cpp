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

    // ---- Bulk SSE2 cullBoxes & OcclusionSnapshot tests ----
    auto mulColMajor = [](const float *p, const float *m, float *out) {
        for (int c = 0; c < 4; ++c)
            for (int r = 0; r < 4; ++r) {
                float v = 0.f;
                for (int k = 0; k < 4; ++k) v += p[4 * k + r] * m[4 * c + k];
                out[4 * c + r] = v;
            }
    };

    OcclusionSnapshot snap{};
    // Initial empty acquire must be safe with 0 walls.
    assert(snap.acquire().phase == 0 && snap.acquire().count == 0);

    // Publish via Job::draw() for a solid 16x16 wall at z = -10 spanning [-8..+8, -8..+8].
    Coverage wallCov;
    wallCov.add(101, 256, solid.data());
    Sweep bulkSweep{};
    View bulkView{&bulkSweep, 42, {}, {}, 1920, 1080, true, true, &snap, 7};
    std::memcpy(bulkView.model, model, sizeof(model));
    std::memcpy(bulkView.projection, proj, sizeof(proj));
    Job bulkJob{&bulkView, &wallCov, 8, {-8, -8, -10}};
    VkMultiDrawIndexedInfoEXT wallPanel{0, 6 * 256, 8 + 4 * 101};
    emitted.clear();
    bulkJob.draw({}, multi, &wallPanel, 1, 23);

    const SnapshotData &pub = snap.acquire();
    assert(pub.phase == 42 && pub.worldSerial == 7 && pub.count == 1);
    // Repeated acquire without new publish returns the exact same snapshot.
    assert(snap.acquire().phase == 42 && snap.acquire().count == 1);

    float vp[16];
    mulColMajor(proj, model, vp);

    // 10 test boxes covering all cases:
    // 0: inside frustum, in front of wall (z=-5) -> VIS_VISIBLE
    // 1: inside frustum, strictly behind wall (z=-20), allowWall=1 -> VIS_WALL_OCCLUDED
    // 2: inside frustum, strictly behind wall (z=-20), allowWall=0 (nameplate protection!) -> VIS_VISIBLE
    // 3: inside frustum, peeking past right edge of wall (x=+16, z=-20) -> VIS_VISIBLE
    // 4: outside frustum (left, x=-40, z=-10), allowWall=1 -> VIS_FRUSTUM_CULLED
    // 5: outside frustum (behind camera, z=+5), allowWall=1 -> VIS_FRUSTUM_CULLED
    // 6: outside frustum (beyond far plane, z=-600), allowWall=1 -> VIS_FRUSTUM_CULLED
    // 7: outside frustum (left, x=-40, z=-10), ignoreFrustum=1, allowWall=0 -> VIS_VISIBLE
    // 8: straddling frustum right edge (x=+10, z=-10, ex=2) -> VIS_VISIBLE
    // 9: NaN/Inf box -> VIS_VISIBLE
    const float testBoxes[10 * 6] = {
         0.f,  0.f,   -5.f, 0.5f, 0.5f, 0.5f, // 0: in front of wall
         0.f,  0.f,  -20.f, 1.0f, 1.0f, 1.0f, // 1: behind wall, allowWall=1
         0.f,  0.f,  -20.f, 1.0f, 1.0f, 1.0f, // 2: behind wall, allowWall=0
        16.f,  0.f,  -20.f, 1.0f, 1.0f, 1.0f, // 3: peeking past wall edge
       -40.f,  0.f,  -10.f, 0.5f, 0.5f, 0.5f, // 4: outside left
         0.f,  0.f,    5.f, 0.5f, 0.5f, 0.5f, // 5: behind camera
         0.f,  0.f, -600.f, 0.5f, 0.5f, 0.5f, // 6: beyond far plane
       -40.f,  0.f,  -10.f, 0.5f, 0.5f, 0.5f, // 7: outside left, ignoreFrustum=1
        10.f,  0.f,  -10.f, 2.0f, 1.0f, 1.0f, // 8: straddling right frustum edge
         0.f,  0.f,  -10.f, INFINITY, 1.f, 1.f // 9: infinite extent -> never culled
    };
    const uint8_t testFlags[10] = {
        CULL_ALLOW_WALL,
        CULL_ALLOW_WALL,
        0,
        CULL_ALLOW_WALL,
        CULL_ALLOW_WALL,
        CULL_ALLOW_WALL,
        CULL_ALLOW_WALL,
        CULL_IGNORE_FRUSTUM,
        CULL_ALLOW_WALL,
        CULL_ALLOW_WALL
    };
    uint8_t out[10]{};
    cullBoxes(testBoxes, testFlags, out, 10, vp, &pub, true);
    assert(out[0] == VIS_VISIBLE);
    assert(out[1] == VIS_WALL_OCCLUDED);
    assert(out[2] == VIS_VISIBLE);
    assert(out[3] == VIS_VISIBLE);
    assert(out[4] == VIS_FRUSTUM_CULLED);
    assert(out[5] == VIS_FRUSTUM_CULLED);
    assert(out[6] == VIS_FRUSTUM_CULLED);
    assert(out[7] == VIS_VISIBLE);
    assert(out[8] == VIS_VISIBLE);
    assert(out[9] == VIS_VISIBLE);

    // allowWalls=false skips wall occlusion while keeping 6-plane frustum culling.
    cullBoxes(testBoxes, testFlags, out, 10, vp, &pub, false);
    assert(out[1] == VIS_VISIBLE);
    assert(out[4] == VIS_FRUSTUM_CULLED);
    assert(out[5] == VIS_FRUSTUM_CULLED);
    assert(out[6] == VIS_FRUSTUM_CULLED);
    assert(out[7] == VIS_VISIBLE);

    // Camera rotation staleness rejection: slightly rotated viewProj must reject stale wall snapshot!
    float rotatedModel[16];
    std::memcpy(rotatedModel, model, sizeof(rotatedModel));
    float a = 0.05f;
    rotatedModel[0] = rotatedModel[10] = std::cos(a);
    rotatedModel[2] = std::sin(a);
    rotatedModel[8] = -rotatedModel[2];
    float rotatedVp[16];
    mulColMajor(proj, rotatedModel, rotatedVp);
    cullBoxes(testBoxes, testFlags, out, 10, rotatedVp, &pub, true);
    assert(out[1] == VIS_VISIBLE); // stale wall snapshot rejected!
    assert(out[4] == VIS_FRUSTUM_CULLED); // frustum check still active for rotated camera!

    // Randomized 6-plane frustum conservatism proof vs exact double-precision vanilla ClippingHelper:
    // Whenever buildFrustum6 rejects a box, ALL 8 corners MUST lie strictly outside at least one exact plane.
    uint32_t bulkFrustumCulled = 0, bulkWallCulled = 0;
    for (int i = 0; i < 128; ++i) {
        float vm[16];
        std::memcpy(vm, model, sizeof(vm));
        float ang = sample(1.2f);
        vm[0] = vm[10] = std::cos(ang);
        vm[2] = std::sin(ang);
        vm[8] = -vm[2];
        float pm[16];
        std::memcpy(pm, proj, sizeof(pm));
        pm[0] = 0.7f + sample(0.25f);
        pm[5] = 1.0f + sample(0.35f);
        float vpMat[16];
        mulColMajor(pm, vm, vpMat);
        double rows[4][4];
        for (int r = 0; r < 4; ++r)
            for (int c = 0; c < 4; ++c)
                rows[r][c] = double(vpMat[4 * c + r]);
        double exactPlanes[6][4];
        for (int c = 0; c < 4; ++c) {
            exactPlanes[0][c] = rows[3][c] - rows[0][c];
            exactPlanes[1][c] = rows[3][c] + rows[0][c];
            exactPlanes[2][c] = rows[3][c] - rows[1][c];
            exactPlanes[3][c] = rows[3][c] + rows[1][c];
            exactPlanes[4][c] = rows[3][c] + rows[2][c];
            exactPlanes[5][c] = rows[3][c] - rows[2][c];
        }
        float rndBoxes[256 * 6];
        uint8_t rndFlags[256];
        uint8_t rndVis[256];
        for (int k = 0; k < 256; ++k) {
            rndBoxes[k * 6 + 0] = sample(80.f);
            rndBoxes[k * 6 + 1] = sample(80.f);
            rndBoxes[k * 6 + 2] = sample(650.f);
            rndBoxes[k * 6 + 3] = 0.05f + std::abs(sample(4.f));
            rndBoxes[k * 6 + 4] = 0.05f + std::abs(sample(4.f));
            rndBoxes[k * 6 + 5] = 0.05f + std::abs(sample(4.f));
            rndFlags[k] = CULL_ALLOW_WALL;
        }
        cullBoxes(rndBoxes, rndFlags, rndVis, 256, vpMat, nullptr, false);
        for (int k = 0; k < 256; ++k) {
            if (rndVis[k] == VIS_FRUSTUM_CULLED) {
                ++bulkFrustumCulled;
                bool rejectedByExact = false;
                for (int p = 0; p < 6 && !rejectedByExact; ++p) {
                    bool allNeg = true;
                    for (int corner = 0; corner < 8; ++corner) {
                        double x = double(rndBoxes[k * 6 + 0]) + (corner & 1 ? 1. : -1.) * double(rndBoxes[k * 6 + 3]);
                        double y = double(rndBoxes[k * 6 + 1]) + (corner & 2 ? 1. : -1.) * double(rndBoxes[k * 6 + 4]);
                        double z = double(rndBoxes[k * 6 + 2]) + (corner & 4 ? 1. : -1.) * double(rndBoxes[k * 6 + 5]);
                        if (exactPlanes[p][0] * x + exactPlanes[p][1] * y + exactPlanes[p][2] * z + exactPlanes[p][3] > 0.0) {
                            allNeg = false;
                            break;
                        }
                    }
                    if (allNeg) rejectedByExact = true;
                }
                assert(rejectedByExact);
            } else if (rndVis[k] == VIS_WALL_OCCLUDED) {
                ++bulkWallCulled;
            }
        }
    }
    assert(bulkFrustumCulled > 10000 && bulkWallCulled == 0);

    std::printf("PASS 5000 perforated surfaces, 131072 view tests (%u hidden, %u outside), "
                "32768 bulk 6-plane frustum tests (%u culled), OcclusionSnapshot, "
                "splits, page replacement and capacity fallback\n",
                hidden, outside, bulkFrustumCulled);
}
