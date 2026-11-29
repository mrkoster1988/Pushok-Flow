"""Inspect Android native ELF headers without executing or extracting a library.

The 16 KiB rules are independent of APK ZIP alignment. Android's guidance:
https://developer.android.com/guide/practices/page-sizes
"""
from dataclasses import dataclass
import struct


PAGE_BYTES = 16 * 1024
MAX_NATIVE_LIBRARY_BYTES = 128 * 1024 * 1024
MAX_PROGRAM_HEADERS = 128
MAX_PROGRAM_TABLE_OFFSET = 1024 * 1024
MAX_SECTION_HEADERS = 4096
ABI_FORMATS = {
    'arm64-v8a': (2, 183),
    'armeabi-v7a': (1, 40),
    'x86_64': (2, 62),
}
PT_LOAD = 1
PT_GNU_RELRO = 0x6474e552


@dataclass(frozen=True)
class NativeElfInfo:
    bits: int
    load_segments: int
    minimum_load_alignment: int
    relro: str


@dataclass(frozen=True)
class _Segment:
    kind: int
    offset: int
    address: int
    file_size: int
    memory_size: int
    alignment: int

    @property
    def end(self) -> int:
        return self.address + self.memory_size


def verify_native_elf(data: bytes, abi: str) -> NativeElfInfo:
    """Validate loader-relevant ELF structure and require 16 KiB only for 64-bit.

    32-bit libraries still have to be well formed and match their advertised
    ABI. Their LOAD alignment is inventory, not a 16 KiB compatibility claim.
    ET_EXEC is accepted alongside ET_DYN because native command-line helpers
    can be packaged as .so files. Optional section tables are checked for file
    bounds; their presence is not required by the Android loader.
    """
    if abi not in ABI_FORMATS:
        raise ValueError('Unsupported native ELF ABI: ' + abi)
    if not 16 <= len(data) <= MAX_NATIVE_LIBRARY_BYTES:
        raise ValueError('Empty, truncated or oversized native ELF')
    elf_class, machine = ABI_FORMATS[abi]
    if data[:4] != b'\x7fELF' or data[5:7] != b'\x01\x01':
        raise ValueError('Invalid native ELF magic, byte order or version')
    if data[4] != elf_class:
        raise ValueError('Native ELF class differs from APK ABI: ' + abi)
    is64 = elf_class == 2
    bits, header_size, entry_size = (64, 64, 56) if is64 else (32, 52, 32)
    if len(data) < header_size:
        raise ValueError('Truncated native ELF header')
    header = struct.unpack_from('<16sHHIQQQIHHHHHH' if is64 else '<16sHHIIIIIHHHHHH', data)
    if header[1] not in (2, 3) or header[3] != 1 or header[8] != header_size:
        raise ValueError('Invalid native ELF type, version or header size')
    if header[2] != machine:
        raise ValueError('Native ELF machine differs from APK ABI: ' + abi)
    phoff, phentsize, phnum = header[5], header[9], header[10]
    if (not header_size <= phoff <= MAX_PROGRAM_TABLE_OFFSET
            or phentsize != entry_size or not 1 <= phnum <= MAX_PROGRAM_HEADERS
            or phoff + phnum * phentsize > len(data)):
        raise ValueError('Invalid, truncated or oversized native ELF program table')
    shoff, shentsize, shnum, shstrings = header[6], header[11], header[12], header[13]
    if shoff or shnum or shstrings:
        section_size = 64 if is64 else 40
        if (shoff < header_size or shentsize != section_size
                or not 1 <= shnum <= MAX_SECTION_HEADERS or shstrings >= shnum
                or shoff + shnum * shentsize > len(data)):
            raise ValueError('Invalid, truncated or oversized native ELF section table')
        for position in range(shoff, shoff + shnum * shentsize, shentsize):
            section = struct.unpack_from('<IIQQQQIIQQ' if is64 else '<IIIIIIIIII', data, position)
            # SHT_NULL and SHT_NOBITS have no file-backed contents to read.
            if section[1] not in (0, 8) and (
                    section[4] > len(data) or section[5] > len(data) - section[4]):
                raise ValueError('Native ELF section exceeds file bounds')

    loads: list[_Segment] = []
    relros: list[_Segment] = []
    for position in range(phoff, phoff + phnum * phentsize, phentsize):
        fields = struct.unpack_from('<IIQQQQQQ' if is64 else '<IIIIIIII', data, position)
        if fields[0] == 0:  # PT_NULL entries carry no defined contents.
            continue
        if is64:
            kind, _, offset, address, _, file_size, memory_size, alignment = fields
        else:
            kind, offset, address, _, file_size, memory_size, _, alignment = fields
        if offset > len(data) or file_size > len(data) - offset:
            raise ValueError('Native ELF segment exceeds file bounds')
        if address + memory_size > 1 << bits:
            raise ValueError('Native ELF segment virtual address overflows')
        if kind not in (PT_LOAD, PT_GNU_RELRO):
            continue
        if file_size > memory_size:
            raise ValueError('Native ELF segment file size exceeds memory size')
        segment = _Segment(kind, offset, address, file_size, memory_size, alignment)
        if kind == PT_GNU_RELRO:
            if relros:
                raise ValueError('Duplicate native ELF GNU_RELRO segment')
            relros.append(segment)
            continue
        if segment in loads:
            raise ValueError('Duplicate native ELF LOAD segment')
        if alignment > 1 and (alignment & (alignment - 1) or (address - offset) % alignment):
            raise ValueError('Invalid native ELF LOAD alignment or offset congruence')
        if is64 and (alignment < PAGE_BYTES or (address - offset) % PAGE_BYTES):
            raise ValueError('Native ELF LOAD does not support 16 KiB pages')
        loads.append(segment)
    if not loads or not any(segment.memory_size for segment in loads):
        raise ValueError('Native ELF has no nonempty LOAD segments')

    relro_status = 'absent'
    if relros:
        relro = relros[0]
        containers = [load for load in loads
                      if load.address <= relro.address and relro.end <= load.end]
        if len(containers) != 1:
            raise ValueError('Native ELF GNU_RELRO must be contained in one LOAD segment')
        load = containers[0]
        if relro.file_size and (
                relro.offset < load.offset
                or relro.offset + relro.file_size > load.offset + load.file_size
                or relro.address - load.address != relro.offset - load.offset):
            raise ValueError('Native ELF GNU_RELRO file mapping differs from containing LOAD')
        if not is64:
            relro_status = '32-bit inventory only'
        elif relro.end % PAGE_BYTES == 0:
            relro_status = '16 KiB aligned end'
        elif relro.end == load.end:
            relro_status = 'ends at containing LOAD end'
        else:
            raise ValueError('Native ELF GNU_RELRO ends within LOAD without 16 KiB alignment')
    return NativeElfInfo(bits, len(loads), min(load.alignment for load in loads), relro_status)
