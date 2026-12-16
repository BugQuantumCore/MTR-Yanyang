// SPDX-License-Identifier: MIT
//
// wrvk.cpp — the Vulkan recorder: pipelines, mesh uploads and frame recording.
//
// All Vulkan entry goes through IVkDispatch. The real dispatch resolves the
// loader dynamically (wrvk_loader.cpp); the tests substitute RecordingDispatch
// and assert on the emitted command stream.

#include "wrvk/wrvk.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#include "vulkan/vulkan.h"

namespace wrvk {

namespace {

void* h2p(uint64_t handle) {
        return reinterpret_cast<void*>(static_cast<uintptr_t>(handle));
}

VkBuffer bufH(uint64_t handle) {
        return static_cast<VkBuffer>(h2p(handle));
}

VkDescriptorSetLayout setLayoutH(uint64_t handle) {
        return static_cast<VkDescriptorSetLayout>(h2p(handle));
}

VkDescriptorSet setH(uint64_t handle) {
        return static_cast<VkDescriptorSet>(h2p(handle));
}

VkDescriptorPool poolH(uint64_t handle) {
        return static_cast<VkDescriptorPool>(h2p(handle));
}

VkPipelineLayout pipelineLayoutH(uint64_t handle) {
        return static_cast<VkPipelineLayout>(h2p(handle));
}

VkRenderPass renderPassH(uint64_t handle) {
        return static_cast<VkRenderPass>(h2p(handle));
}

VkShaderModule shaderModuleH(uint64_t handle) {
        return static_cast<VkShaderModule>(h2p(handle));
}

VkImage imageH(uint64_t handle) {
        return static_cast<VkImage>(h2p(handle));
}

VkImageView imageViewH(uint64_t handle) {
        return static_cast<VkImageView>(h2p(handle));
}

VkSampler samplerH(uint64_t handle) {
        return static_cast<VkSampler>(h2p(handle));
}

VkImageLayout imageLayoutH(uint32_t layout) {
        return static_cast<VkImageLayout>(layout);
}

} // namespace

// Shader keys carried by MSG_LOAD_SHADERS.
static constexpr uint32_t SHADER_CUTOUT = 0;
static constexpr uint32_t SHADER_TRANSLUCENT = 1;
static constexpr uint32_t SHADER_BEACON = 2;

// RenderStage ordinals from org.mtr.resource.RenderStage.
static constexpr uint32_t STAGE_LIGHT = 0;
static constexpr uint32_t STAGE_ALWAYS_ON_LIGHT = 1;
static constexpr uint32_t STAGE_INTERIOR = 2;
static constexpr uint32_t STAGE_INTERIOR_TRANSLUCENT = 3;
static constexpr uint32_t STAGE_EXTERIOR = 4;
static constexpr uint32_t STAGE_COUNT = 5;

// Descriptor set / binding layout.
static constexpr uint32_t SET_SAMPLER = 0;
static constexpr uint32_t SET_UBO = 1;
static constexpr uint32_t UBO_SLOTS = 64;      // 128 B payload, device-aligned stride
static constexpr uint32_t POOL_RING = 8;      // > any sane swapchain in-flight depth (2 recordFrames per MC frame)
static constexpr uint32_t MAX_MESHES = 2048;   // vkAllocateMemory budget guard
static constexpr uint32_t UBO_BYTES = 128;
// Descriptor sets per drain pass. One set is allocated per DISTINCT texture
// (see the per-call cache in recordFrame), so this bounds distinct textures
// visible in one pass — a generous multiple of any realistic MTR scene. The
// first revision allocated one set per ITEM with a 512 budget, and a busy
// station (several trains + platform doors + rails) blew through it, silently
// dropping every item past the 512th ("partially transparent" models).
static constexpr uint32_t POOL_MAX_SETS = 4096;
// Room for the complete external table plus every descriptor this pass can
// allocate. Generations retain storage across frames without stale handles.
static constexpr uint32_t TEXTURE_CACHE_SIZE = 16384;

// Native texture pool budget (v2): mirrors the wrcore message-budget and the
// Java NativeTextureManager upload cap.
static constexpr uint32_t MAX_TEXTURES = 4096;
static constexpr uint32_t MAX_TEXTURE_DIM = 16384;

// std140 frame uniform block: mat4 P; vec4 FogColor; float FogStart; float
// FogEnd; vec4 Light0; vec4 Light1 — offsets 0/64/80/84/96/112, size 128.
// std140 aligns each vec4 to 16 bytes; the two fog scalars leave 8 bytes of padding.
static constexpr uint32_t UBO_P_OFF = 0;
static constexpr uint32_t UBO_FOG_COLOR_OFF = 64;
static constexpr uint32_t UBO_FOG_START_OFF = 80;
static constexpr uint32_t UBO_FOG_END_OFF = 84;
static constexpr uint32_t UBO_LIGHT0_OFF = 96;
static constexpr uint32_t UBO_LIGHT1_OFF = 112;

// Push constants (128 B guaranteed): vec4 Color; mat4 MV; mat3 N (3×vec4).
static constexpr uint32_t PUSH_BYTES = 128;
static constexpr uint32_t PUSH_COLOR_OFF = 0;
static constexpr uint32_t PUSH_MV_OFF = 16;
static constexpr uint32_t PUSH_N_OFF = 80;

struct WrvkRecorder::Impl {
        IVkDispatch& dispatchRef;

        explicit Impl(IVkDispatch& dispatch)
                : dispatchRef(dispatch) {
        }

        std::mutex mutex;
        wrx::HostHandles host{};
        bool hostReady{false};
        VkPhysicalDeviceMemoryProperties memoryProperties{};
        uint64_t uboStride{UBO_BYTES};

        std::unordered_map<uint32_t, std::pair<std::vector<uint8_t>, std::vector<uint8_t>>> shaders;
        bool shadersDirty{true};

        uint64_t samplerSetLayout{0};
        uint64_t uboSetLayout{0};
        uint64_t pipelineLayout{0};

        uint64_t uboBuffer{0};
        uint64_t uboMemory{0};
        uint64_t uboPool{0};
        void* uboMapped{nullptr};
        uint64_t uboSets[UBO_SLOTS]{};

        uint64_t pools[POOL_RING]{};
        uint64_t frameCounter{0};
        struct TexSetEntry {
                uint64_t generation{0};
                uint32_t key{0};
                uint64_t view{0};
                uint64_t sampler{0};
                uint64_t set{0};
        };
        std::array<TexSetEntry, TEXTURE_CACHE_SIZE> textureCache{};

        TexSetEntry& textureEntry(uint32_t key, uint64_t generation) {
                uint32_t bucket = (key * 2654435761u) & (TEXTURE_CACHE_SIZE - 1);
                while (textureCache[bucket].generation == generation && textureCache[bucket].key != key) {
                        bucket = (bucket + 1) & (TEXTURE_CACHE_SIZE - 1);
                }
                return textureCache[bucket];
        }

        uint64_t currentRenderPass{0};
        uint64_t pipelines[STAGE_COUNT]{};

        struct MeshGpu {
                uint64_t buffer{0};
                uint64_t memory{0};
                void* mapped{nullptr};
                uint64_t indexOffset{0};
                uint32_t indexCount{0};
                int refs{0};
                const void* meshPtr{nullptr};
                uint8_t kd[4]{255, 255, 255, 255}; // material diffuse colour (v2)
        };
        std::unordered_map<const void*, MeshGpu> gpuByMesh;
        // meshId -> the GPU record it is bound to. Besides the owning mesh
        // address (what freeMesh needs to find the shared gpuByMesh entry) the
        // id entry caches the ADDRESS of that entry, so the per-item loop in
        // recordFrame needs one lookup instead of two chained ones. The address
        // is stable: unordered_map keeps its nodes put across rehashes, and the
        // id entry never outlives the gpu entry it points to (freeMesh erases
        // the id first; destroyAll clears both).
        struct MeshRef {
                const void* meshPtr{nullptr};
                MeshGpu* gpu{nullptr};
        };
        std::unordered_map<uint32_t, MeshRef> meshIdToPtr;

        // -----------------------------------------------------------------
        // Native texture pool (v2). Java uploads RGBA8 pixels once per
        // texture (dynamic textures re-upload); the copy into the device-local
        // image is recorded on the next frame's command buffer.
        // -----------------------------------------------------------------
        struct TextureGpu {
                uint64_t image{0};
                uint64_t memory{0};
                uint64_t view{0};
                uint64_t sampler{0};
                uint64_t stagingBuffer{0};
                uint64_t stagingMemory{0};
                void* stagingMapped{nullptr};
                uint32_t width{0};
                uint32_t height{0};
                bool pendingUpload{false};
                bool everUploaded{false};
        };
        std::unordered_map<uint32_t, TextureGpu> textures; // keyed by texture key
        std::vector<uint32_t> pendingTextureOrder;         // upload order (dedup via pendingUpload)

        bool fatal{false};
        /** One-shot stderr warn when the per-pass descriptor set budget is hit. */
        bool descriptorBudgetWarned{false};

        ~Impl() { destroyAll(); }

        void destroyAll() {
                if (!hostReady) {
                        return;
                }
                dispatchDeviceWaitIdle();
                for (uint32_t i = 0; i < STAGE_COUNT; i++) {
                        if (pipelines[i] != 0) {
                                destroyPipeline(pipelines[i]);
                                pipelines[i] = 0;
                        }
                }
                for (uint64_t& pool : pools) {
                        if (pool != 0) {
                                destroyPool(pool);
                                pool = 0;
                        }
                }
                for (auto& entry : gpuByMesh) {
                        destroyMesh(entry.second);
                }
                gpuByMesh.clear();
                meshIdToPtr.clear();
                for (auto& entry : textures) {
                        destroyTexture(entry.second);
                }
                textures.clear();
                pendingTextureOrder.clear();
                if (uboBuffer != 0) {
                        destroyBuffer(uboBuffer);
                        uboBuffer = 0;
                }
                if (uboMemory != 0) {
                        if (uboMapped != nullptr) {
                                d().unmapMemory(device(), uboMemory);
                        }
                        freeMem(uboMemory);
                        uboMemory = 0;
                        uboMapped = nullptr;
                }
                if (uboPool != 0) {
                        destroyPool(uboPool);
                        uboPool = 0;
                }
                if (pipelineLayout != 0) {
                        destroyPipelineLayout(pipelineLayout);
                        pipelineLayout = 0;
                }
                if (samplerSetLayout != 0) {
                        destroySetLayout(samplerSetLayout);
                        samplerSetLayout = 0;
                }
                if (uboSetLayout != 0) {
                        destroySetLayout(uboSetLayout);
                        uboSetLayout = 0;
                }
                std::fill(std::begin(uboSets), std::end(uboSets), 0);
                currentRenderPass = 0;
                hostReady = false;
        }

        // dispatch helpers (IVkDispatch& lives on the recorder)
        IVkDispatch& d();

        uint64_t device() const { return host.device; }

        void dispatchDeviceWaitIdle() { d().deviceWaitIdle(device()); }
        void destroyPipeline(uint64_t p) { d().destroyPipeline(device(), p); }
        void destroyPool(uint64_t p) { d().destroyDescriptorPool(device(), p); }
        void destroyBuffer(uint64_t b) { d().destroyBuffer(device(), b); }
        void freeMem(uint64_t m) { d().freeMemory(device(), m); }
        void destroyPipelineLayout(uint64_t l) { d().destroyPipelineLayout(device(), l); }
        void destroySetLayout(uint64_t l) { d().destroyDescriptorSetLayout(device(), l); }

        void destroyMesh(MeshGpu& mesh) {
                if (mesh.buffer != 0) {
                        destroyBuffer(mesh.buffer);
                }
                if (mesh.memory != 0) {
                        if (mesh.mapped != nullptr) {
                                d().unmapMemory(device(), mesh.memory);
                                mesh.mapped = nullptr;
                        }
                        freeMem(mesh.memory);
                }
        }

        // destroy the per-texture GPU objects; destroyTextureStorage keeps the
        // sampler (dimension changes reuse it), destroyTexture frees it too
        void destroyTextureStorage(TextureGpu& texture) {
                if (texture.stagingMapped != nullptr) {
                        d().unmapMemory(device(), texture.stagingMemory);
                        texture.stagingMapped = nullptr;
                }
                if (texture.stagingBuffer != 0) {
                        destroyBuffer(texture.stagingBuffer);
                        texture.stagingBuffer = 0;
                }
                if (texture.stagingMemory != 0) {
                        freeMem(texture.stagingMemory);
                        texture.stagingMemory = 0;
                }
                if (texture.view != 0) {
                        d().destroyImageView(device(), texture.view);
                        texture.view = 0;
                }
                if (texture.image != 0) {
                        d().destroyImage(device(), texture.image);
                        texture.image = 0;
                }
                if (texture.memory != 0) {
                        freeMem(texture.memory);
                        texture.memory = 0;
                }
                texture.everUploaded = false;
        }

        void destroyTexture(TextureGpu& texture) {
                destroyTextureStorage(texture);
                if (texture.sampler != 0) {
                        d().destroySampler(device(), texture.sampler);
                        texture.sampler = 0;
                }
                texture.pendingUpload = false;
        }

        // find a HOST_VISIBLE | HOST_COHERENT memory type
        int32_t hostVisibleMemoryType(uint32_t memoryTypeBits) {
                const auto& props = memoryProperties;
                const VkMemoryPropertyFlags wanted = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
                for (uint32_t i = 0; i < props.memoryTypeCount; i++) {
                        if ((memoryTypeBits & (1u << i)) != 0 && (props.memoryTypes[i].propertyFlags & wanted) == wanted) {
                                return static_cast<int32_t>(i);
                        }
                }
                return -1;
        }

        // DEVICE_LOCAL memory type among the allowed bits for an image,
        // falling back to any allowed type (integrated GPUs expose everything
        // through one heap anyway).
        int32_t deviceLocalMemoryType(uint32_t memoryTypeBits) {
                const auto& props = memoryProperties;
                int32_t anyType = -1;
                for (uint32_t i = 0; i < props.memoryTypeCount; i++) {
                        if ((memoryTypeBits & (1u << i)) == 0) {
                                continue;
                        }
                        if (anyType < 0) {
                                anyType = static_cast<int32_t>(i);
                        }
                        if ((props.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                                return static_cast<int32_t>(i);
                        }
                }
                return anyType;
        }

        bool allocateAndMap(VkBufferCreateInfo& bufferInfo, uint64_t& outBuffer, uint64_t& outMemory, void** outMapped) {
                VkMemoryRequirements requirements{};
                {
                        if (d().createBuffer(device(), &bufferInfo, &outBuffer) != VK_SUCCESS) {
                                return false;
                        }
                        d().getBufferMemoryRequirements(device(), outBuffer, &requirements);
                }
                VkMemoryAllocateInfo allocInfo{};
                allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
                allocInfo.allocationSize = requirements.size;
                const int32_t type = hostVisibleMemoryType(requirements.memoryTypeBits);
                if (type < 0) {
                        destroyBuffer(outBuffer);
                        outBuffer = 0;
                        return false;
                }
                allocInfo.memoryTypeIndex = static_cast<uint32_t>(type);
                if (d().allocateMemory(device(), &allocInfo, &outMemory) != VK_SUCCESS) {
                        destroyBuffer(outBuffer);
                        outBuffer = 0;
                        return false;
                }
                if (d().bindBufferMemory(device(), outBuffer, outMemory, 0) != VK_SUCCESS) {
                        destroyBuffer(outBuffer);
                        freeMem(outMemory);
                        outBuffer = 0;
                        outMemory = 0;
                        return false;
                }
                if (d().mapMemory(device(), outMemory, 0, VK_WHOLE_SIZE, outMapped) != VK_SUCCESS) {
                        destroyBuffer(outBuffer);
                        freeMem(outMemory);
                        outBuffer = 0;
                        outMemory = 0;
                        return false;
                }
                return true;
        }

        // create the image + device-local memory + view + mapped staging
        // buffer for one pool texture; on failure everything is unwound
        bool createTextureStorage(TextureGpu& texture) {
                VkImageCreateInfo imageInfo{};
                imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
                imageInfo.imageType = VK_IMAGE_TYPE_2D;
                imageInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
                imageInfo.extent.width = texture.width;
                imageInfo.extent.height = texture.height;
                imageInfo.extent.depth = 1;
                imageInfo.mipLevels = 1;
                imageInfo.arrayLayers = 1;
                imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
                imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
                imageInfo.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
                imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
                if (d().createImage(device(), &imageInfo, &texture.image) != VK_SUCCESS) {
                        texture.image = 0;
                        return false;
                }
                VkMemoryRequirements requirements{};
                d().getImageMemoryRequirements(device(), texture.image, &requirements);
                const int32_t imageType = deviceLocalMemoryType(requirements.memoryTypeBits);
                if (imageType < 0) {
                        destroyTextureStorage(texture);
                        return false;
                }
                VkMemoryAllocateInfo imageAlloc{};
                imageAlloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
                imageAlloc.allocationSize = requirements.size;
                imageAlloc.memoryTypeIndex = static_cast<uint32_t>(imageType);
                if (d().allocateMemory(device(), &imageAlloc, &texture.memory) != VK_SUCCESS) {
                        texture.memory = 0;
                        destroyTextureStorage(texture);
                        return false;
                }
                if (d().bindImageMemory(device(), texture.image, texture.memory, 0) != VK_SUCCESS) {
                        destroyTextureStorage(texture);
                        return false;
                }
                VkImageViewCreateInfo viewInfo{};
                viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
                viewInfo.image = imageH(texture.image);
                viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
                viewInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
                viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
                viewInfo.subresourceRange.baseMipLevel = 0;
                viewInfo.subresourceRange.levelCount = 1;
                viewInfo.subresourceRange.baseArrayLayer = 0;
                viewInfo.subresourceRange.layerCount = 1;
                if (d().createImageView(device(), &viewInfo, &texture.view) != VK_SUCCESS) {
                        texture.view = 0;
                        destroyTextureStorage(texture);
                        return false;
                }
                // staging buffer, same pattern as mesh uploads
                VkBufferCreateInfo stagingInfo{};
                stagingInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                stagingInfo.size = static_cast<uint64_t>(texture.width) * texture.height * 4;
                stagingInfo.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
                stagingInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                if (!allocateAndMap(stagingInfo, texture.stagingBuffer, texture.stagingMemory, &texture.stagingMapped)) {
                        destroyTextureStorage(texture);
                        return false;
                }
                return true;
        }

        // record the pending pool uploads on this frame's command buffer;
        // keys that cannot be processed yet (staging not mapped) stay pending.
        // The order list is compacted in place (stable: surviving keys keep
        // their upload order) so a flush allocates nothing; the old version
        // built a second vector and swapped it in.
        void flushPendingTextureUploads(uint64_t cmd) {
                if (pendingTextureOrder.empty()) {
                        return;
                }
                std::vector<uint32_t>& order = pendingTextureOrder;
                size_t kept = 0;
                const size_t count = order.size();
                for (size_t i = 0; i < count; i++) {
                        const uint32_t key = order[i];
                        const auto it = textures.find(key);
                        if (it == textures.end() || !it->second.pendingUpload) {
                                continue; // freed / already flushed duplicate
                        }
                        TextureGpu& texture = it->second;
                        if (texture.stagingMapped == nullptr) {
                                order[kept++] = key; // not ready yet — leave pending
                                continue;
                        }
                        const bool reupload = texture.everUploaded;
                        VkImageMemoryBarrier barrier{};
                        barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
                        barrier.srcAccessMask = reupload
                                ? (VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT)
                                : 0;
                        barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                        barrier.oldLayout = reupload ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED;
                        barrier.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
                        barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                        barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                        barrier.image = imageH(texture.image);
                        barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
                        barrier.subresourceRange.baseMipLevel = 0;
                        barrier.subresourceRange.levelCount = 1;
                        barrier.subresourceRange.baseArrayLayer = 0;
                        barrier.subresourceRange.layerCount = 1;
                        const VkPipelineStageFlags srcStage = reupload
                                ? (VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT)
                                : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
                        d().cmdPipelineBarrier(cmd, srcStage, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                0, nullptr, 0, nullptr, 1, &barrier);

                        VkBufferImageCopy region{};
                        region.bufferOffset = 0;
                        region.bufferRowLength = 0;
                        region.bufferImageHeight = 0;
                        region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
                        region.imageSubresource.mipLevel = 0;
                        region.imageSubresource.baseArrayLayer = 0;
                        region.imageSubresource.layerCount = 1;
                        region.imageOffset.x = 0;
                        region.imageOffset.y = 0;
                        region.imageOffset.z = 0;
                        region.imageExtent.width = texture.width;
                        region.imageExtent.height = texture.height;
                        region.imageExtent.depth = 1;
                        d().cmdCopyBufferToImage(cmd, texture.stagingBuffer, texture.image,
                                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

                        barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                        barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
                        barrier.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
                        barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                        d().cmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0,
                                0, nullptr, 0, nullptr, 1, &barrier);

                        texture.pendingUpload = false;
                        texture.everUploaded = true;
                }
                // Shrink to the survivors; the capacity stays, so the list
                // never re-allocates during a session's re-uploads either.
                order.resize(kept);
        }
};

IVkDispatch& WrvkRecorder::Impl::d() {
        return dispatchRef;
}

// ---------------------------------------------------------------------------
// native rendering math (v2) — JOML parity
// ---------------------------------------------------------------------------

void mat4Mul(const float* a, const float* b, float* out) {
        for (uint32_t c = 0; c < 4; c++) {
                for (uint32_t r = 0; r < 4; r++) {
                        float sum = 0.0F;
                        for (uint32_t k = 0; k < 4; k++) {
                                sum += a[k * 4 + r] * b[c * 4 + k];
                        }
                        out[c * 4 + r] = sum;
                }
        }
}

void normalMatrixFromMv(const float* mv, float* out12) {
        // upper-left 3×3 of mv in column-major storage: s[c*3+r] = mv[c*4+r]
        // (three columns of three, read straight out of the 4×4)
        const float s[9] = {
                mv[0], mv[1], mv[2],
                mv[4], mv[5], mv[6],
                mv[8], mv[9], mv[10],
        };
        // mathematical A[r][c] = s[c*3+r]:
        //   A00=s0 A01=s3 A02=s6
        //   A10=s1 A11=s4 A12=s7
        //   A20=s2 A21=s5 A22=s8
        const float a00 = s[0], a01 = s[3], a02 = s[6];
        const float a10 = s[1], a11 = s[4], a12 = s[7];
        const float a20 = s[2], a21 = s[5], a22 = s[8];
        const float det = a00 * (a11 * a22 - a12 * a21)
                - a01 * (a10 * a22 - a12 * a20)
                + a02 * (a10 * a21 - a11 * a20);
        if (det == 0.0F) {
                // degenerate (JOML would produce NaNs); identity keeps the
                // pipeline sane
                out12[0] = 1.0F; out12[1] = 0.0F; out12[2] = 0.0F; out12[3] = 0.0F;
                out12[4] = 0.0F; out12[5] = 1.0F; out12[6] = 0.0F; out12[7] = 0.0F;
                out12[8] = 0.0F; out12[9] = 0.0F; out12[10] = 1.0F; out12[11] = 0.0F;
                return;
        }
        // N = (A^-1)^T = cofactor(A) / det(A); the cofactor matrix rows become
        // the push-area columns exactly like JOML invert().transpose().get()
        const float invDet = 1.0F / det;
        const float n00 = (a11 * a22 - a12 * a21) * invDet; // column 0
        const float n10 = -(a01 * a22 - a02 * a21) * invDet;
        const float n20 = (a01 * a12 - a02 * a11) * invDet;
        const float n01 = -(a10 * a22 - a12 * a20) * invDet; // column 1
        const float n11 = (a00 * a22 - a02 * a20) * invDet;
        const float n21 = -(a00 * a12 - a02 * a10) * invDet;
        const float n02 = (a10 * a21 - a11 * a20) * invDet; // column 2
        const float n12 = -(a00 * a21 - a01 * a20) * invDet;
        const float n22 = (a00 * a11 - a01 * a10) * invDet;
        out12[0] = n00; out12[1] = n10; out12[2] = n20; out12[3] = 0.0F;
        out12[4] = n01; out12[5] = n11; out12[6] = n21; out12[7] = 0.0F;
        out12[8] = n02; out12[9] = n12; out12[10] = n22; out12[11] = 0.0F;
}

float brightnessForStage(uint32_t stage, uint32_t light) {
        switch (stage) {
                case STAGE_LIGHT:
                case STAGE_ALWAYS_ON_LIGHT:
                case STAGE_INTERIOR:
                case STAGE_INTERIOR_TRANSLUCENT:
                        return 1.0F; // RenderStage.isFullBrightness()
                default:
                        // Java's `(float) light / 0xF` on the raw packed int —
                        // the ratio itself is deliberately not clamped
                        return static_cast<float>(light) / 15.0F;
        }
}

// ---------------------------------------------------------------------------
// lifecycle
// ---------------------------------------------------------------------------

WrvkRecorder::WrvkRecorder(IVkDispatch& dispatch) : impl_(new Impl(dispatch)), dispatch_(dispatch) {
}

WrvkRecorder::~WrvkRecorder() = default;

void WrvkRecorder::attachHost(const wrx::HostHandles& host) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (impl_->hostReady && impl_->host.device == host.device && impl_->host.physicalDevice == host.physicalDevice) {
                return;
        }
        impl_->destroyAll();
        host_ = {};
        impl_->host = host;
        if (!host.valid || host.device == 0 || host.physicalDevice == 0 || host.maxPushConstants < PUSH_BYTES) {
                return;
        }
        // Mark ownership before the first allocation so partial initialization
        // follows exactly the same cleanup path as a complete recorder.
        impl_->hostReady = true;
        const bool initialized = [&]() {
                VkPhysicalDeviceProperties properties{};
                impl_->d().getPhysicalDeviceProperties(host.physicalDevice, &properties);
                const uint64_t alignment = std::max<uint64_t>(1, properties.limits.minUniformBufferOffsetAlignment);
                impl_->uboStride = (UBO_BYTES + alignment - 1) / alignment * alignment;
                impl_->d().getPhysicalDeviceMemoryProperties(host.physicalDevice, &impl_->memoryProperties);
                // create the descriptor set layouts, pipeline layout, UBO ring and pools
                VkDescriptorSetLayoutBinding samplerBinding{};
                samplerBinding.binding = 0;
                samplerBinding.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                samplerBinding.descriptorCount = 1;
                samplerBinding.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
                VkDescriptorSetLayoutCreateInfo samplerLayoutInfo{};
                samplerLayoutInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
                samplerLayoutInfo.bindingCount = 1;
                samplerLayoutInfo.pBindings = &samplerBinding;
                if (impl_->d().createDescriptorSetLayout(impl_->device(), &samplerLayoutInfo, &impl_->samplerSetLayout) != VK_SUCCESS) {
                        return false;
                }

                VkDescriptorSetLayoutBinding uboBinding{};
                uboBinding.binding = 0;
                uboBinding.descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                uboBinding.descriptorCount = 1;
                uboBinding.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
                VkDescriptorSetLayoutCreateInfo uboLayoutInfo{};
                uboLayoutInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
                uboLayoutInfo.bindingCount = 1;
                uboLayoutInfo.pBindings = &uboBinding;
                if (impl_->d().createDescriptorSetLayout(impl_->device(), &uboLayoutInfo, &impl_->uboSetLayout) != VK_SUCCESS) {
                        return false;
                }

                VkPushConstantRange pushRange{};
                pushRange.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
                pushRange.offset = 0;
                pushRange.size = PUSH_BYTES;
                const VkDescriptorSetLayout setLayouts[2] = {setLayoutH(impl_->samplerSetLayout), setLayoutH(impl_->uboSetLayout)};
                VkPipelineLayoutCreateInfo layoutInfo{};
                layoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
                layoutInfo.setLayoutCount = 2;
                layoutInfo.pSetLayouts = setLayouts;
                layoutInfo.pushConstantRangeCount = 1;
                layoutInfo.pPushConstantRanges = &pushRange;
                if (impl_->d().createPipelineLayout(impl_->device(), &layoutInfo, &impl_->pipelineLayout) != VK_SUCCESS) {
                        return false;
                }

                // UBO ring: 128-byte payloads with device-aligned descriptor offsets.
                VkBufferCreateInfo uboInfo{};
                uboInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                uboInfo.size = UBO_SLOTS * impl_->uboStride;
                uboInfo.usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
                uboInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                if (!impl_->allocateAndMap(uboInfo, impl_->uboBuffer, impl_->uboMemory, &impl_->uboMapped)) {
                        return false;
                }

                // one UBO descriptor set per slot, never reset
                if (impl_->uboBuffer != 0) {
                        VkDescriptorPoolCreateInfo poolInfo{};
                        poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
                        poolInfo.maxSets = UBO_SLOTS;
                        VkDescriptorPoolSize size{};
                        size.type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                        size.descriptorCount = UBO_SLOTS;
                        poolInfo.poolSizeCount = 1;
                        poolInfo.pPoolSizes = &size;
                        if (impl_->d().createDescriptorPool(impl_->device(), &poolInfo, &impl_->uboPool) != VK_SUCCESS) {
                                return false;
                        }
                        VkDescriptorSetAllocateInfo allocInfo{};
                        allocInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
                        allocInfo.descriptorPool = poolH(impl_->uboPool);
                        allocInfo.descriptorSetCount = 1;
                        VkDescriptorSetLayout uboLayoutHandle = setLayoutH(impl_->uboSetLayout);
                        allocInfo.pSetLayouts = &uboLayoutHandle;
                        for (uint32_t slot = 0; slot < UBO_SLOTS; slot++) {
                                uint64_t set = 0;
                                if (impl_->d().allocateDescriptorSets(impl_->device(), &allocInfo, &set) != VK_SUCCESS) {
                                        return false;
                                } else {
                                        VkDescriptorBufferInfo bufferInfo{};
                                        bufferInfo.buffer = bufH(impl_->uboBuffer);
                                        bufferInfo.offset = slot * impl_->uboStride;
                                        bufferInfo.range = UBO_BYTES;
                                        VkWriteDescriptorSet write{};
                                        write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                                        write.dstSet = setH(set);
                                        write.dstBinding = 0;
                                        write.descriptorCount = 1;
                                        write.descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                                        write.pBufferInfo = &bufferInfo;
                                        impl_->d().updateDescriptorSets(impl_->device(), 1, &write, 0, nullptr);
                                        impl_->uboSets[slot] = set;
                                }
                        }
                }

                // rotating per-frame pools for sampler sets
                for (uint32_t i = 0; i < POOL_RING; i++) {
                        VkDescriptorPoolCreateInfo poolInfo{};
                        poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
                        poolInfo.flags = 0; // reset per reuse, no FREE_DESCRIPTOR_SET_BIT needed
                        poolInfo.maxSets = POOL_MAX_SETS;
                        VkDescriptorPoolSize size{};
                        size.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                        size.descriptorCount = POOL_MAX_SETS;
                        poolInfo.poolSizeCount = 1;
                        poolInfo.pPoolSizes = &size;
                        if (impl_->d().createDescriptorPool(impl_->device(), &poolInfo, &impl_->pools[i]) != VK_SUCCESS) {
                                return false;
                        }
                }
                return true;
        }();
        if (!initialized) {
                impl_->destroyAll();
                return;
        }
        host_ = host;
        impl_->shadersDirty = true;
}

void WrvkRecorder::uploadShader(uint32_t key, const uint8_t* code, uint32_t size) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (key > SHADER_BEACON || code == nullptr || size < 4) {
                return;
        }
        uint32_t vertSize = 0;
        std::memcpy(&vertSize, code, sizeof(uint32_t));
        if (vertSize == 0 || vertSize >= size - 4 || (vertSize & 3) != 0 || ((size - 4 - vertSize) & 3) != 0) {
                return;
        }
        auto pair = std::make_pair(std::vector<uint8_t>(code + 4, code + 4 + vertSize),
                std::vector<uint8_t>(code + 4 + vertSize, code + size));
        impl_->shaders[key] = std::move(pair);
        impl_->shadersDirty = true;
}

// ---------------------------------------------------------------------------
// mesh upload / free
// ---------------------------------------------------------------------------

bool WrvkRecorder::uploadMesh(uint32_t meshId, const wrx::GpuMesh& mesh, const uint8_t kd[4]) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (!impl_->hostReady || impl_->fatal) {
                return false;
        }
        const void* meshPtr = &mesh;
        const auto existing = impl_->meshIdToPtr.find(meshId);
        if (existing != impl_->meshIdToPtr.end() && existing->second.meshPtr == meshPtr) {
                return true; // re-upload of the same pair
        }
        auto gpuIt = impl_->gpuByMesh.find(meshPtr);
        if (gpuIt == impl_->gpuByMesh.end()) {
                if (impl_->gpuByMesh.size() >= MAX_MESHES) {
                        return false;
                }
                const uint64_t vertexBytes = mesh.vertices.size();
                const uint64_t indexBytes = mesh.indices.size() * sizeof(uint32_t);
                VkBufferCreateInfo bufferInfo{};
                bufferInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                bufferInfo.size = vertexBytes + indexBytes;
                bufferInfo.usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
                bufferInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                Impl::MeshGpu gpu{};
                if (!impl_->allocateAndMap(bufferInfo, gpu.buffer, gpu.memory, &gpu.mapped)) {
                        return false;
                }
                std::memcpy(gpu.mapped, mesh.vertices.data(), vertexBytes);
                std::memcpy(static_cast<uint8_t*>(gpu.mapped) + vertexBytes, mesh.indices.data(), indexBytes);
                gpu.indexOffset = vertexBytes;
                gpu.indexCount = static_cast<uint32_t>(mesh.indices.size());
                gpu.refs = 0;
                gpu.meshPtr = meshPtr;
                if (kd != nullptr) {
                        std::memcpy(gpu.kd, kd, sizeof(gpu.kd));
                }
                gpuIt = impl_->gpuByMesh.emplace(meshPtr, gpu).first;
        }
        if (kd != nullptr) {
                std::memcpy(gpuIt->second.kd, kd, sizeof(gpuIt->second.kd));
        }
        impl_->meshIdToPtr[meshId] = Impl::MeshRef{meshPtr, &gpuIt->second};
        gpuIt->second.refs++;
        return true;
}

void WrvkRecorder::freeMesh(uint32_t meshId) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        const auto idIt = impl_->meshIdToPtr.find(meshId);
        if (idIt == impl_->meshIdToPtr.end()) {
                return;
        }
        const void* meshPtr = idIt->second.meshPtr;
        impl_->meshIdToPtr.erase(idIt);
        const auto gpuIt = impl_->gpuByMesh.find(meshPtr);
        if (gpuIt == impl_->gpuByMesh.end()) {
                return;
        }
        if (--gpuIt->second.refs > 0) {
                return;
        }
        // The mesh may still be referenced by an in-flight frame, so retire it
        // only after the device drains. Frees happen at resource reload, where a
        // hitch is already expected.
        impl_->dispatchDeviceWaitIdle();
        impl_->destroyMesh(gpuIt->second);
        impl_->gpuByMesh.erase(gpuIt);
}

size_t WrvkRecorder::liveGpuMeshCount() const {
        return const_cast<WrvkRecorder*>(this)->impl_->meshIdToPtr.size();
}

uint64_t WrvkRecorder::pipelineFor(uint32_t stage) const {
        return stage < STAGE_COUNT ? const_cast<WrvkRecorder*>(this)->impl_->pipelines[stage] : 0;
}

// ---------------------------------------------------------------------------
// texture pool (v2)
// ---------------------------------------------------------------------------

bool WrvkRecorder::uploadTexture(uint32_t key, uint32_t width, uint32_t height, const uint8_t* rgbaPixels, uint32_t byteCount) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (!impl_->hostReady || impl_->fatal) {
                return false;
        }
        if (rgbaPixels == nullptr || width == 0 || height == 0 || width > MAX_TEXTURE_DIM || height > MAX_TEXTURE_DIM) {
                return false;
        }
        if (static_cast<uint64_t>(byteCount) != static_cast<uint64_t>(width) * height * 4) {
                return false;
        }
        auto it = impl_->textures.find(key);
        if (it != impl_->textures.end()) {
                Impl::TextureGpu& texture = it->second;
                if (texture.width == width && texture.height == height) {
                        // re-upload into the existing staging buffer
                        std::memcpy(texture.stagingMapped, rgbaPixels, byteCount);
                        if (!texture.pendingUpload) {
                                texture.pendingUpload = true;
                                impl_->pendingTextureOrder.push_back(key);
                        }
                        return true;
                }
                // dimensions changed: retire the old storage (the sampler
                // survives) and rebuild below; a fresh image starts UNDEFINED
                impl_->dispatchDeviceWaitIdle();
                impl_->destroyTextureStorage(texture);
        } else {
                if (impl_->textures.size() >= MAX_TEXTURES) {
                        std::fprintf(stderr, "[wrvk] texture pool full (%u live textures); refusing key %u\n",
                                static_cast<unsigned>(MAX_TEXTURES), key);
                        return false;
                }
                it = impl_->textures.emplace(key, Impl::TextureGpu{}).first;
                // one sampler per pool entry, shared across re-uploads; MTR
                // textures tile, so the address mode must be REPEAT
                VkSamplerCreateInfo samplerInfo{};
                samplerInfo.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
                samplerInfo.magFilter = VK_FILTER_LINEAR;
                samplerInfo.minFilter = VK_FILTER_LINEAR;
                samplerInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_REPEAT;
                samplerInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_REPEAT;
                samplerInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_REPEAT;
                samplerInfo.anisotropyEnable = VK_FALSE;
                samplerInfo.maxAnisotropy = 1.0F;
                samplerInfo.borderColor = VK_BORDER_COLOR_INT_OPAQUE_BLACK;
                samplerInfo.unnormalizedCoordinates = VK_FALSE;
                samplerInfo.compareEnable = VK_FALSE;
                samplerInfo.compareOp = VK_COMPARE_OP_ALWAYS;
                samplerInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
                samplerInfo.mipLodBias = 0.0F;
                samplerInfo.minLod = 0.0F;
                samplerInfo.maxLod = 0.0F;
                if (impl_->d().createSampler(impl_->device(), &samplerInfo, &it->second.sampler) != VK_SUCCESS) {
                        it->second.sampler = 0;
                        impl_->textures.erase(it);
                        return false;
                }
        }
        it->second.width = width;
        it->second.height = height;
        if (!impl_->createTextureStorage(it->second)) {
                // unwind fully: the fresh entry must not linger half-built
                impl_->dispatchDeviceWaitIdle();
                impl_->destroyTexture(it->second);
                impl_->textures.erase(it);
                return false;
        }
        std::memcpy(it->second.stagingMapped, rgbaPixels, byteCount);
        if (!it->second.pendingUpload) {
                it->second.pendingUpload = true;
                impl_->pendingTextureOrder.push_back(key);
        }
        return true;
}

void WrvkRecorder::freeTexture(uint32_t key) {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        const auto it = impl_->textures.find(key);
        if (it == impl_->textures.end()) {
                return;
        }
        // The image may still be sampled by an in-flight frame, so retire it
        // only after the device drains — the same discipline as freeMesh.
        impl_->dispatchDeviceWaitIdle();
        impl_->destroyTexture(it->second);
        impl_->textures.erase(it);
        impl_->pendingTextureOrder.erase(
                std::remove(impl_->pendingTextureOrder.begin(), impl_->pendingTextureOrder.end(), key),
                impl_->pendingTextureOrder.end());
}

size_t WrvkRecorder::liveTextureCount() const {
        return const_cast<WrvkRecorder*>(this)->impl_->textures.size();
}

// ---------------------------------------------------------------------------
// pipeline creation (per render pass, invalidated by shader or pass changes)
// ---------------------------------------------------------------------------

static uint32_t shaderKeyForStage(uint32_t stage) {
        switch (stage) {
                case STAGE_LIGHT:
                case STAGE_ALWAYS_ON_LIGHT:
                        return SHADER_BEACON;
                case STAGE_INTERIOR:
                case STAGE_EXTERIOR:
                        return SHADER_CUTOUT;
                case STAGE_INTERIOR_TRANSLUCENT:
                default:
                        return SHADER_TRANSLUCENT;
        }
}

static void stageBlendConfig(uint32_t stage, bool& blend, bool& cullOff, bool& depthWriteOff) {
        switch (stage) {
                case STAGE_LIGHT:
                        blend = false;
                        cullOff = true;
                        depthWriteOff = false;
                        break;
                case STAGE_ALWAYS_ON_LIGHT:
                        blend = true;
                        cullOff = true;
                        depthWriteOff = true;
                        break;
                case STAGE_INTERIOR:
                case STAGE_EXTERIOR:
                        blend = false;
                        cullOff = false;
                        depthWriteOff = false;
                        break;
                case STAGE_INTERIOR_TRANSLUCENT:
                default:
                        blend = true;
                        cullOff = false;
                        depthWriteOff = false;
                        break;
        }
}

bool WrvkRecorder::recordFrame(const wrx::FrameHeader& header, const uint8_t* externals, const uint8_t* items) {
        // The lock spans the whole pass on purpose: the per-item loop walks the
        // id/texture tables by reference (Impl::MeshRef, TexSetEntry), so a
        // concurrent uploadMesh/freeMesh must not run mid-pass. It is never
        // contended in practice — every caller already holds the domain mutex
        // (wrcore_record_frame and the build handlers), which serialises the
        // poller against the render thread.
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (!impl_->hostReady || header.cmdBuffer == 0 || header.renderPass == 0) {
                return false;
        }
        if (impl_->shaders.size() < 3) {
                return false; // Java must load all three shader pairs first
        }

        // (re)create pipelines when the render pass or shaders changed
        const bool passChanged = header.renderPass != impl_->currentRenderPass;
        if (passChanged || impl_->shadersDirty) {
                impl_->dispatchDeviceWaitIdle();
                for (uint32_t s = 0; s < STAGE_COUNT; s++) {
                        if (impl_->pipelines[s] != 0) {
                                impl_->destroyPipeline(impl_->pipelines[s]);
                                impl_->pipelines[s] = 0;
                        }
                }
                for (uint32_t s = 0; s < STAGE_COUNT; s++) {
                        const uint32_t shaderKey = shaderKeyForStage(s);
                        const auto& pair = impl_->shaders[shaderKey];
                        VkShaderModuleCreateInfo vertInfo{}, fragInfo{};
                        vertInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
                        vertInfo.codeSize = pair.first.size();
                        vertInfo.pCode = reinterpret_cast<const uint32_t*>(pair.first.data());
                        fragInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
                        fragInfo.codeSize = pair.second.size();
                        fragInfo.pCode = reinterpret_cast<const uint32_t*>(pair.second.data());
                        uint64_t vertModule = 0, fragModule = 0;
                        if (impl_->d().createShaderModule(impl_->device(), &vertInfo, &vertModule) != VK_SUCCESS ||
                                impl_->d().createShaderModule(impl_->device(), &fragInfo, &fragModule) != VK_SUCCESS) {
                                if (vertModule != 0) {
                                        impl_->d().destroyShaderModule(impl_->device(), vertModule);
                                }
                                if (fragModule != 0) {
                                        impl_->d().destroyShaderModule(impl_->device(), fragModule);
                                }
                                return false;
                        }

                        VkPipelineShaderStageCreateInfo stages[2]{};
                        stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                        stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
                        stages[0].module = shaderModuleH(vertModule);
                        stages[0].pName = "main";
                        stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
                        stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
                        stages[1].module = shaderModuleH(fragModule);
                        stages[1].pName = "main";

                        VkVertexInputBindingDescription binding{};
                        binding.stride = wrx::VERTEX_BYTES;
                        VkVertexInputAttributeDescription attributes[3]{};
                        attributes[0].location = 0; // vec3 float position
                        attributes[0].binding = 0;
                        attributes[0].format = VK_FORMAT_R32G32B32_SFLOAT;
                        attributes[0].offset = 0;
                        attributes[1].location = 1; // vec2 float uv
                        attributes[1].binding = 0;
                        attributes[1].format = VK_FORMAT_R32G32_SFLOAT;
                        attributes[1].offset = 12;
                        attributes[2].location = 2; // snorm8 normal (xyz + pad)
                        attributes[2].binding = 0;
                        attributes[2].format = VK_FORMAT_R8G8B8A8_SNORM;
                        attributes[2].offset = 20;

                        VkPipelineVertexInputStateCreateInfo vertexInput{};
                        vertexInput.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
                        vertexInput.vertexBindingDescriptionCount = 1;
                        vertexInput.pVertexBindingDescriptions = &binding;
                        vertexInput.vertexAttributeDescriptionCount = 3;
                        vertexInput.pVertexAttributeDescriptions = attributes;

                        VkPipelineInputAssemblyStateCreateInfo inputAssembly{};
                        inputAssembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
                        inputAssembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

                        VkPipelineViewportStateCreateInfo viewportState{};
                        viewportState.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
                        viewportState.viewportCount = 1;
                        viewportState.scissorCount = 1;

                        VkPipelineRasterizationStateCreateInfo raster{};
                        raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
                        raster.polygonMode = VK_POLYGON_MODE_FILL;
                        raster.lineWidth = 1.0F;

                        bool blend, cullOff, depthWriteOff;
                        stageBlendConfig(s, blend, cullOff, depthWriteOff);
                        raster.cullMode = cullOff ? VK_CULL_MODE_NONE : VK_CULL_MODE_BACK_BIT;
                        raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;

                        VkPipelineMultisampleStateCreateInfo multisample{};
                        multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
                        const uint32_t samples = std::max(1u, impl_->host.sampleCount);
                        multisample.rasterizationSamples = static_cast<VkSampleCountFlagBits>(samples);

                        VkPipelineDepthStencilStateCreateInfo depth{};
                        depth.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
                        depth.depthTestEnable = VK_TRUE;
                        depth.depthWriteEnable = depthWriteOff ? VK_FALSE : VK_TRUE;
                        depth.depthCompareOp = VK_COMPARE_OP_LESS_OR_EQUAL;

                        VkPipelineColorBlendAttachmentState colorAttachment{};
                        colorAttachment.blendEnable = blend ? VK_TRUE : VK_FALSE;
                        colorAttachment.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
                        colorAttachment.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
                        colorAttachment.colorBlendOp = VK_BLEND_OP_ADD;
                        colorAttachment.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
                        colorAttachment.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
                        colorAttachment.alphaBlendOp = VK_BLEND_OP_ADD;
                        colorAttachment.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;

                        VkPipelineColorBlendStateCreateInfo colorBlend{};
                        colorBlend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
                        colorBlend.attachmentCount = 1;
                        colorBlend.pAttachments = &colorAttachment;

                        const VkDynamicState dynamicStates[2] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
                        VkPipelineDynamicStateCreateInfo dynamic{};
                        dynamic.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
                        dynamic.dynamicStateCount = 2;
                        dynamic.pDynamicStates = dynamicStates;

                        VkGraphicsPipelineCreateInfo pipelineInfo{};
                        pipelineInfo.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
                        pipelineInfo.stageCount = 2;
                        pipelineInfo.pStages = stages;
                        pipelineInfo.pVertexInputState = &vertexInput;
                        pipelineInfo.pInputAssemblyState = &inputAssembly;
                        pipelineInfo.pViewportState = &viewportState;
                        pipelineInfo.pRasterizationState = &raster;
                        pipelineInfo.pMultisampleState = &multisample;
                        pipelineInfo.pDepthStencilState = &depth;
                        pipelineInfo.pColorBlendState = &colorBlend;
                        pipelineInfo.pDynamicState = &dynamic;
                        pipelineInfo.layout = pipelineLayoutH(impl_->pipelineLayout);
                        pipelineInfo.renderPass = renderPassH(header.renderPass);
                        pipelineInfo.subpass = 0;

                        uint64_t pipeline = 0;
                        const uint32_t result = impl_->d().createGraphicsPipelines(impl_->device(), 0, 1, &pipelineInfo, &pipeline);
                        impl_->d().destroyShaderModule(impl_->device(), vertModule);
                        impl_->d().destroyShaderModule(impl_->device(), fragModule);
                        if (result != VK_SUCCESS) {
                                return false;
                        }
                        impl_->pipelines[s] = pipeline;
                }
                impl_->currentRenderPass = header.renderPass;
                impl_->shadersDirty = false;
        }

        // v2: flush pending pool texture uploads onto this frame's command
        // buffer before any draw can sample them (zero-item frames flush too —
        // the frame ack still happens, so uploads must not wait for items)
        IVkDispatch& d = impl_->d();
        const uint64_t cmd = header.cmdBuffer;
        impl_->flushPendingTextureUploads(cmd);

        // Advance even when descriptor allocation later fails: resetting the
        // same pool on the next pass would invalidate draws already recorded.
        const uint64_t frameIndex = impl_->frameCounter++;
        const uint64_t generation = frameIndex + 1;
        // frame uniforms into the rotating UBO slot
        const uint64_t slot = frameIndex % UBO_SLOTS;
        float* ubo = reinterpret_cast<float*>(static_cast<uint8_t*>(impl_->uboMapped) + slot * impl_->uboStride);
        {
                // Written straight into the mapped ring; the 128 bytes are
                // fully covered by the copies below except for the std140
                // padding between fogEnd and light0 (offsets 88..96), so only
                // that is zeroed — the old version memset the whole block and
                // then overwrote 120 of its 128 bytes every frame.
                uint8_t* raw = reinterpret_cast<uint8_t*>(ubo);
                std::memset(raw + UBO_FOG_END_OFF + sizeof(float), 0, UBO_LIGHT0_OFF - (UBO_FOG_END_OFF + sizeof(float)));
                std::memcpy(raw + UBO_P_OFF, header.projection, sizeof(header.projection));
                std::memcpy(raw + UBO_FOG_COLOR_OFF, header.fogColor, sizeof(header.fogColor));
                std::memcpy(raw + UBO_FOG_START_OFF, &header.fogStart, sizeof(float));
                std::memcpy(raw + UBO_FOG_END_OFF, &header.fogEnd, sizeof(float));
                std::memcpy(raw + UBO_LIGHT0_OFF, header.lightDir0, sizeof(header.lightDir0));
                std::memcpy(raw + UBO_LIGHT1_OFF, header.lightDir1, sizeof(header.lightDir1));
        }

        if ((header.reserved1a & wrx::FRAME_FLAG_HOST_DYNAMIC_STATE) == 0) {
                d.cmdSetViewport(cmd, 0.0F, static_cast<float>(header.viewportHeight), static_cast<float>(header.viewportWidth), -static_cast<float>(header.viewportHeight));
                d.cmdSetScissor(cmd, 0, 0, header.viewportWidth, header.viewportHeight);
        }

        uint64_t pool = impl_->pools[frameIndex % POOL_RING];
        d.resetDescriptorPool(impl_->device(), pool);
        VkDescriptorSetAllocateInfo setAlloc{};
        setAlloc.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        setAlloc.descriptorPool = poolH(pool);
        setAlloc.descriptorSetCount = 1;
        VkDescriptorSetLayout samplerLayoutHandle = setLayoutH(impl_->samplerSetLayout);
        setAlloc.pSetLayouts = &samplerLayoutHandle;

        // per-frame external texture overrides (animated textures VulkanMod
        // still owns), laid out as FrameExternal[externalTextureCount] — they
        // shadow pool entries with the same key
        const wrx::FrameExternal* externalTable = reinterpret_cast<const wrx::FrameExternal*>(externals);
        const uint32_t externalCount = externals != nullptr
                ? std::min(header.externalTextureCount, wrx::FRAME_MAX_EXTERNAL)
                : 0;
        // Seed a reusable open-addressed table once per pass. Looking up a
        // texture is then O(1) for every draw, including when thousands of
        // train parts share it. The old vector cache and external-table scans
        // repeated O(distinct textures) work for every item.
        for (uint32_t e = 0; e < externalCount; e++) {
                const auto& external = externalTable[e];
                auto& entry = impl_->textureEntry(external.key, generation);
                if (entry.generation != generation) {
                        entry = {generation, external.key, external.view, external.sampler, 0};
                }
        }

        uint64_t lastPipeline = 0;
        uint64_t lastTextureSet = 0;
        uint64_t lastVertexBuffer = 0;
        uint64_t lastIndexOffset = 0;
        float lastPose[16]{};
        float lastMv[16]{};
        float lastNormal[12]{};
        bool haveTransform = false;
        bool anyDrawn = false;
        // One-entry mesh cache: consecutive items of a single-material model
        // repeat the meshId, and trains place the same carriage many times in a
        // row, so most items skip even the single id lookup.
        uint32_t lastMeshId = 0;
        const Impl::MeshGpu* lastMesh = nullptr;

        for (uint32_t i = 0; i < header.itemCount; i++) {
                const auto* item = reinterpret_cast<const wrx::FrameItem*>(items + static_cast<size_t>(i) * sizeof(wrx::FrameItem));
                if (item->stage >= STAGE_COUNT) {
                        continue;
                }
                // ONE hash lookup per item (the id entry carries the GPU
                // record's address, see Impl::MeshRef); the old version chained
                // meshIdToPtr and gpuByMesh, hashing a pointer per item.
                const Impl::MeshGpu* mesh = (item->meshId == lastMeshId) ? lastMesh : nullptr;
                if (mesh == nullptr) {
                        const auto refIt = impl_->meshIdToPtr.find(item->meshId);
                        if (refIt != impl_->meshIdToPtr.end()) {
                                mesh = refIt->second.gpu;
                                lastMeshId = item->meshId;
                                lastMesh = mesh;
                        }
                }
                if (mesh == nullptr) {
                        continue;
                }
                const Impl::MeshGpu& gpu = *mesh;

                auto& texture = impl_->textureEntry(item->textureKey, generation);
                if (texture.generation != generation || texture.view == 0) {
                        const auto texIt = impl_->textures.find(item->textureKey);
                        if (texIt == impl_->textures.end()) {
                                continue;
                        }
                        texture = {generation, item->textureKey, texIt->second.view, texIt->second.sampler, 0};
                }
                if (texture.view == 0 || texture.sampler == 0) {
                        continue;
                }

                const uint64_t pipeline = impl_->pipelines[item->stage];
                if (pipeline == 0) {
                        continue;
                }
                if (pipeline != lastPipeline) {
                        d.cmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
                        lastPipeline = pipeline;
                }

                uint64_t textureSet = texture.set;
                if (textureSet == 0) {
                        if (d.allocateDescriptorSets(impl_->device(), &setAlloc, &textureSet) != VK_SUCCESS) {
                                if (!impl_->descriptorBudgetWarned) {
                                        impl_->descriptorBudgetWarned = true;
                                        std::fprintf(stderr, "[wrvk] descriptor set budget (%u distinct textures) reached; the remaining draws of this pass were dropped\n",
                                                        static_cast<unsigned>(POOL_MAX_SETS));
                                }
                                return anyDrawn;
                        }
                        texture.set = textureSet;
                        VkDescriptorImageInfo imageInfo{};
                        imageInfo.sampler = samplerH(texture.sampler);
                        imageInfo.imageView = imageViewH(texture.view);
                        imageInfo.imageLayout = imageLayoutH(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                        VkWriteDescriptorSet write{};
                        write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                        write.dstSet = setH(textureSet);
                        write.dstBinding = 0;
                        write.descriptorCount = 1;
                        write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                        write.pImageInfo = &imageInfo;
                        d.updateDescriptorSets(impl_->device(), 1, &write, 0, nullptr);
                }
                if (textureSet != lastTextureSet) {
                        const uint64_t sets[2] = {textureSet, impl_->uboSets[slot]};
                        d.cmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, impl_->pipelineLayout, SET_SAMPLER, 2, sets, 0, nullptr);
                        lastTextureSet = textureSet;
                }

                // push constants: vec4 colour (Kd × brightness, computed here)
                // + mat4 MV (view × pose, computed here) + mat3 N
                // (inverse-transpose of MV's upper 3×3, computed here)
                float push[PUSH_BYTES / 4];
                const float brightness = brightnessForStage(item->stage, item->light);
                for (uint32_t c = 0; c < 4; c++) {
                        // Java's Math.round = floor(x + 0.5) semantics via
                        // lrintf (round-half-up for the non-negative products
                        // this always sees), then the per-channel clamp
                        int v = static_cast<int>(std::lrintf(static_cast<float>(gpu.kd[c]) * brightness));
                        if (v < 0) {
                                v = 0;
                        }
                        if (v > 255) {
                                v = 255;
                        }
                        push[c] = static_cast<float>(v) * (1.0F / 255.0F);
                }
                // Adjacent materials of one model use the same pose. Reuse
                // its MV and inverse-transpose instead of repeating the same
                // matrix arithmetic for each material.
                if (!haveTransform || std::memcmp(lastPose, item->pose, sizeof(lastPose)) != 0) {
                        std::memcpy(lastPose, item->pose, sizeof(lastPose));
                        mat4Mul(header.view, item->pose, lastMv);
                        normalMatrixFromMv(lastMv, lastNormal);
                        haveTransform = true;
                }
                std::memcpy(reinterpret_cast<uint8_t*>(push) + PUSH_MV_OFF, lastMv, sizeof(lastMv));
                std::memcpy(reinterpret_cast<uint8_t*>(push) + PUSH_N_OFF, lastNormal, sizeof(lastNormal));
                d.cmdPushConstants(cmd, impl_->pipelineLayout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, PUSH_BYTES, push);

                const uint64_t buffer = gpu.buffer;
                const uint64_t offset = 0;
                if (buffer != lastVertexBuffer || gpu.indexOffset != lastIndexOffset) {
                        d.cmdBindVertexBuffers(cmd, 0, 1, &buffer, &offset);
                        d.cmdBindIndexBuffer(cmd, buffer, gpu.indexOffset, VK_INDEX_TYPE_UINT32);
                        lastVertexBuffer = buffer;
                        lastIndexOffset = gpu.indexOffset;
                }
                d.cmdDrawIndexed(cmd, gpu.indexCount, 1, 0, 0, 0);
                anyDrawn = true;
        }

        return anyDrawn || header.itemCount == 0;
}

} // namespace wrvk
