# Camera, USB, graphics and audio: what is offered, composed, and refused

Every device is attached only when it was **asked for** (the Devices question) and, for a camera or USB device, **chosen** from
the nodes the service probed a moment ago. The agent checks the choice again against a fresh probe at validate and create time,
so an unplugged, renumbered or never-permitted node is refused with a reason. Nothing is dropped to make a request pass, and
nothing is attached by default.

## Matrix

| Device | Podman (you) | libvirt (session) | libvirt (system) |
| --- | --- | --- | --- |
| Sound | PipeWire socket mounted (`PIPEWIRE_SOCKET` checked at create) | `<audio type='pipewire'>` + HDA sound with an **output-only** codec | `<audio type='spice'>` + output-only codec; needs a SPICE display |
| Microphone | Same PipeWire socket as sound (one socket, no split) | PipeWire audio + HDA **duplex** codec; x86-64 guests only; also gives the guest a sound device | `<audio type='spice'>` + HDA **duplex** codec; x86-64 guests only; needs a SPICE display and the viewer (see below) |
| Camera | One chosen `/dev/videoN`, passed as `--device` | A **USB** camera only, passed as its whole USB device (`<hostdev type='usb'>`) | Same as session |
| USB device | One chosen `/dev/bus/usb/BBB/DDD`, passed as `--device` | One chosen node as `<hostdev type='usb'>`; libvirt must list `usb` hostdev support | Same as session |
| Graphics card | `/dev/dri` render node (`DRI_RENDER_NODE`) | virtio GPU with OpenGL through SPICE (`VIRTIO_3D`); needs a full desktop, not Windows | Not offered |

Composition with the rest is unchanged: virtiofs shares, SPICE display, opt-in first-boot setup and Windowcast viewing are
independent spec fields. Device evidence is added to a plan only for the device asked for.

## The SPICE microphone

libvirt's `<audio type='spice'/>` with an HDA `<codec type='duplex'/>` lets the guest open the SPICE **record** channel
(SPICE channel type 6). The channel carries the guest's recording requests to a SPICE client, and the client's audio helper
captures this computer's microphone. So the route is only as live as the viewer:

- The duplex codec exists only when the microphone was selected. Without it the codec is output-only, as before.
- `mytop-view-compartment` reads the domain XML itself (never the viewer process) and starts the SPICE viewer with
  `--microphone` only for a domain whose sound device is duplex **and** wired to SPICE audio. Otherwise the viewer refuses
  the record channel exactly as it always did, and the broker re-checks the XML on every channel it hands out.
- The viewer window's title says **Microphone shared** while this is on, so a person looking at the window can tell.
- With no viewer open the guest hears silence. Closing the viewer ends the recording.
- On the session connection the planner keeps the direct PipeWire route (it works with no viewer open); the agent and
  viewer also accept a session VM created with `spiceAudio` and `microphone`.

## USB cameras in a VM

libvirt has no route for a `/dev/video` node, only for a USB device. The probe therefore maps each observed video node to its USB
device through sysfs: `/sys/class/video4linux/videoN/device` resolves to a USB interface, and its ancestor with `busnum` and
`devnum` is the device, giving `/dev/bus/usb/BBB/DDD`. The mapping is reported per node (`cameras` in the host report):

- **USB device** the node belongs to, the product name, and the **other functions of the same device** (audio such as a
  microphone, buttons, storage), read from each interface's class. The guest receives the whole device, so all of these go
  with it. The UI and the plan say so before Create, and the created VM's notes say it again.
- A node with **no USB device** (built-in MIPI or PCI camera, virtual camera) or whose USB device the service may not open is
  listed with a reason and **cannot be chosen** for a VM. Nothing is invented for it.
- The spec carries both the video node and its USB device (`cameras`). At validate and create the agent maps the node again;
  a node that is gone, no longer USB, or now maps to another device is refused with the old and new device named.
- A camera is one USB device: it cannot also be listed under USB devices, and it counts against the limit of eight.

## Boundaries that are real, not bugs

- **Sound is no longer silently a microphone.** libvirt gives an HDA controller a duplex codec when none is named. VMs now name
  the output-only codec unless the microphone was selected. For containers PipeWire has one socket for playing and recording,
  so a container that can play sound can also record; the plan warns (`PLAN_PIPEWIRE_SOUND_AND_MICROPHONE`).
- **Non-USB cameras never reach a VM.** There is no libvirt route for them and none is invented. Containers still take any
  accessible `/dev/videoN`.
- **USB nodes name a bus position, not a device.** A replug can give another device the same number between choosing and
  creating. The agent re-checks that the node is still listed (and for a camera that the node still maps to the same bus
  position), not that it is the same hardware. A VM definition keeps the address, and libvirt refuses to start it if nothing
  is there; the VM must then be recreated with a new choice.
- **System connection runs as libvirt's QEMU user.** The probe tests access for the service user, not that user. This is why
  the graphics card is not offered on `libvirt (system)`: the render node cannot be verified from here. USB (and so a
  camera) is passed because libvirtd adjusts device access itself. The system microphone does not touch the host's PipeWire
  at all; it is captured by the viewer in your session.
- **Windows** has no in-box driver for virtio GPU, so the graphics card is refused for it, and the microphone/sound need the
  guest's own HDA driver (in the Windows image).
- **Host audio capture belongs to the viewer.** The viewer uses spice-gtk's own audio backend (PulseAudio protocol, which
  PipeWire serves). If that backend is not available the viewer refuses to open with the microphone granted instead of
  silently running without it.
- **Real hardware is not exercised by tests.** The native tests use fake hosts, fixtures and generated XML. They prove the
  validation and the shape of what is sent, not that a given camera, microphone or GPU works inside a guest.
