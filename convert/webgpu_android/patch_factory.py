"""Makes ONNX Runtime's WebGPU plugin offer a GPU device on Android.

A plugin execution provider attaches to the hardware devices ONNX Runtime finds. On Android its
device discovery only reports the CPU (core/platform/device_discovery_default.cc), so the WebGPU
plugin would offer nothing. WebGPU picks the physical GPU by itself (Dawn, through Vulkan), so the
plugin registers one GPU device entry on its own, exactly as it already does for its "virtual"
device, but marked usable and with the allocators of a real one.

  python patch_factory.py <onnxruntime source folder>
"""
import pathlib
import sys

path = pathlib.Path(sys.argv[1]) / "onnxruntime/core/providers/webgpu/ep/factory.cc"
text = path.read_text()
anchor = "  // If the environment allows virtual devices, register a virtual GPU EP device"
if text.count(anchor) != 1:
    raise SystemExit("factory.cc changed: the place to patch was not found")
addition = """#if defined(__ANDROID__)
  // ORT's device discovery finds no GPU on Android; Dawn selects the physical GPU (Vulkan) itself.
  if (num_ep_devices == 0 && num_ep_devices < max_ep_devices) {
    if (factory->virtual_hw_device_ == nullptr) {
      ORT_API_RETURN_IF_ERROR(Api().ep.CreateHardwareDevice(OrtHardwareDeviceType::OrtHardwareDeviceType_GPU,
                                                            /*vendor_id=*/0, /*device_id=*/0,
                                                            GetVendorImpl(this_ptr), nullptr,
                                                            &factory->virtual_hw_device_));
    }
    OrtEpDevice* ep_device = nullptr;
    ORT_API_RETURN_IF_ERROR(Api().ep.CreateEpDevice(this_ptr, factory->virtual_hw_device_,
                                                    nullptr, nullptr, &ep_device));
    ORT_API_RETURN_IF_ERROR(Api().ep.EpDevice_AddAllocatorInfo(ep_device, factory->default_memory_info_));
    ORT_API_RETURN_IF_ERROR(Api().ep.EpDevice_AddAllocatorInfo(ep_device, factory->readonly_memory_info_));
    ep_devices[num_ep_devices++] = ep_device;
    return nullptr;
  }
#endif

"""
path.write_text(text.replace(anchor, addition + anchor))
print("patched", path)
