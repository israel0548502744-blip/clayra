"""Two changes to ONNX Runtime's WebGPU plugin before it is built for Android.

1. A GPU device. A plugin execution provider attaches to the hardware devices ONNX Runtime finds. On
   Android its device discovery only reports the CPU (core/platform/device_discovery_default.cc), so the
   plugin would offer nothing. WebGPU picks the physical GPU by itself (Dawn, through Vulkan), so when
   none was found the plugin registers one GPU entry on its own, as it already does for its "virtual"
   device, but usable and with the allocators of a real one.

2. Shader variables declared without a value ("var a : T;"). WGSL says they start at zero every time the
   declaration is reached, also in a loop, but the compiled shader can keep the previous pass's value:
   attention over more than one block of tokens then came out wrong (0.03 relative error on Mesa's Vulkan
   driver, 1e-7 with this change). Every such declaration in the shader templates gets an explicit zero.

  python patch_ort.py <onnxruntime source folder>
"""
import pathlib
import re
import sys

root = pathlib.Path(sys.argv[1]) / "onnxruntime"
path = root / "core/providers/webgpu/ep/factory.cc"
text = path.read_text()
anchor = "  // If the environment allows virtual devices, register a virtual GPU EP device"
if text.count(anchor) != 1:
    raise SystemExit("factory.cc changed: the place to patch was not found")
addition = """  // ORT's device discovery found no GPU (always so on Android); Dawn selects the physical GPU itself.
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

"""
path.write_text(text.replace(anchor, addition + anchor))
print("patched", path.name)

total = 0
for folder in ("contrib_ops/webgpu", "core/providers/webgpu"):
    for f in sorted((root / folder).rglob("*.wgsl.template")):
        new, n = re.subn(r"(?m)^(\s*var \w+)\s*:\s*([^=;]+?)\s*;", r"\1 : \2 = \2();", f.read_text())
        if n:
            f.write_text(new)
            total += n
            print(f"  {n} variables in {f.name}")
if total < 4:
    raise SystemExit("the shader templates changed: nothing to patch")
