"""The active WireGuard APK gate must inspect all native ELF, independently of ZIP alignment."""
from contextlib import ExitStack, redirect_stdout
import io
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
import native_elf as ELF
import verify_android_apk as APK

ABIS = ('arm64-v8a', 'armeabi-v7a', 'x86_64')
LIBRARIES = ('libflutter.so', 'libapp.so', 'libwg-go.so', 'libwg.so', 'libwg-quick.so')
MANIFEST = '''E: manifest
  E: application
    A: android:extractNativeLibs=(type 0x12)0xffffffff
    E: service (line=10)
      A: android:name="com.wireguard.android.backend.GoBackend$VpnService"
      A: android:exported(0x01010010)=(type 0x12)0x0
      A: android:permission="android.permission.BIND_VPN_SERVICE"
'''


def program(kind=ELF.PT_LOAD, *, offset=0, address=0, file_size=512,
            memory_size=0x9000, alignment=0x4000):
    return (kind, offset, address, file_size, memory_size, alignment)


def relro(end, *, start=0x100):
    return program(ELF.PT_GNU_RELRO, offset=start, address=start,
                   file_size=0x100, memory_size=end - start, alignment=1)


def elf(abi='arm64-v8a', *, alignment=0x4000, programs=None):
    """Small complete ELF fixtures with independently specified program headers."""
    elf_class, machine = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'x86_64': (2, 62)}[abi]
    is64 = elf_class == 2
    header_size, entry_size = (64, 56) if is64 else (52, 32)
    programs = [program(alignment=alignment)] if programs is None else programs
    size = max(header_size + entry_size * len(programs),
               *(item[1] + item[3] for item in programs))
    if size > 65536:
        raise ValueError('Use a header mutation for oversized test fixtures')
    data = bytearray(size)
    struct.pack_into('<16sHHIQQQIHHHHHH' if is64 else '<16sHHIIIIIHHHHHH', data, 0,
                     b'\x7fELF' + bytes((elf_class, 1, 1)) + bytes(9),
                     3, machine, 1, 0, header_size, 0, 0,
                     header_size, entry_size, len(programs), 0, 0, 0)
    for index, (kind, offset, address, file_size, memory_size, alignment) in enumerate(programs):
        values = ((kind, 5, offset, address, address, file_size, memory_size, alignment) if is64
                  else (kind, offset, address, address, file_size, memory_size, 5, alignment))
        struct.pack_into('<IIQQQQQQ' if is64 else '<IIIIIIII', data,
                         header_size + entry_size * index, *values)
    return bytes(data)


def changed(data, offset, encoding, value):
    mutable = bytearray(data)
    struct.pack_into(encoding, mutable, offset, value)
    return bytes(mutable)


def wireguard_files(*, abis=ABIS, jit=False):
    return {f'lib/{abi}/{library}': elf(abi, alignment=(4096 if abi == 'armeabi-v7a'
                                                     and library.startswith('libwg') else 16384))
            for abi in abis for library in LIBRARIES if not jit or library != 'libapp.so'}


class ElfStructureAndRelroTests(unittest.TestCase):
    def test_each_abi_is_identified_and_32_bit_4k_is_inventory_only(self):
        for abi in ABIS:
            with self.subTest(abi=abi):
                alignment = 4096 if abi == 'armeabi-v7a' else 16384
                result = ELF.verify_native_elf(elf(abi, alignment=alignment), abi)
                self.assertEqual(result.bits, 32 if abi == 'armeabi-v7a' else 64)
                self.assertEqual(result.minimum_load_alignment, alignment)
                self.assertEqual(result.load_segments, 1)
                self.assertEqual(result.relro, 'absent')

    def test_three_android_relro_cases_pass_for_both_64_bit_abis(self):
        cases = (([program()], 'absent'),
                 ([program(), relro(0x4000)], '16 KiB aligned end'),
                 ([program(memory_size=0x9001), relro(0x9001)], 'ends at containing LOAD end'))
        for abi in ('arm64-v8a', 'x86_64'):
            for programs, expected in cases:
                with self.subTest(abi=abi, expected=expected):
                    self.assertEqual(ELF.verify_native_elf(elf(abi, programs=programs), abi).relro, expected)

    def test_relro_with_following_writable_data_requires_aligned_end(self):
        for abi in ('arm64-v8a', 'x86_64'):
            with self.subTest(abi=abi), self.assertRaisesRegex(ValueError, 'GNU_RELRO.*16 KiB'):
                ELF.verify_native_elf(elf(abi, programs=[program(), relro(0x4001)]), abi)
        result = ELF.verify_native_elf(elf('armeabi-v7a', programs=[
            program(alignment=4096), relro(0x4001)]), 'armeabi-v7a')
        self.assertEqual(result.relro, '32-bit inventory only')

    def test_relro_cannot_use_unrelated_load_end_or_claim_an_aligned_unmapped_range(self):
        programs = [program(memory_size=0x2000),
                    program(offset=0x4000, address=0x4000, memory_size=0x5001), relro(0x9001)]
        for values in (programs, [program(memory_size=0x2000), relro(0x4000)]):
            with self.subTest(programs=values), self.assertRaisesRegex(ValueError, 'contained in one LOAD'):
                ELF.verify_native_elf(elf(programs=values), 'arm64-v8a')

    def test_relro_file_mapping_and_duplicates_fail_closed(self):
        invalid_mapping = program(ELF.PT_GNU_RELRO, offset=0x80, address=0x100,
                                  file_size=0x100, memory_size=0x3f00, alignment=1)
        for programs, message in (([program(), invalid_mapping], 'file mapping'),
                                  ([program(), relro(0x4000), relro(0x4000)], 'Duplicate.*GNU_RELRO'),
                                  ([program(), program()], 'Duplicate.*LOAD')):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                ELF.verify_native_elf(elf(programs=programs), 'arm64-v8a')

    def test_load_alignment_and_congruence_are_checked_in_every_load(self):
        for abi in ('arm64-v8a', 'x86_64'):
            for alignment in (0, 1, 4096, 8192, 24576):
                with self.subTest(abi=abi, alignment=alignment), self.assertRaisesRegex(ValueError, 'LOAD'):
                    ELF.verify_native_elf(elf(abi, alignment=alignment), abi)
            for address, alignment in ((0x1000, 0x4000), (0x4000, 0x10000)):
                with self.subTest(address=address), self.assertRaisesRegex(ValueError, 'congruence'):
                    ELF.verify_native_elf(elf(abi, programs=[program(address=address, alignment=alignment)]), abi)
            with self.assertRaisesRegex(ValueError, 'LOAD'):
                ELF.verify_native_elf(elf(abi, programs=[program(memory_size=512),
                    program(offset=0x4000, address=0x8000, alignment=4096)]), abi)
        ELF.verify_native_elf(elf(alignment=65536), 'arm64-v8a')

    def test_class_machine_and_header_fields_cannot_be_disguised_by_an_apk_path(self):
        original = elf()
        mutations = ((4, '<B', 1), (5, '<B', 2), (6, '<B', 0), (16, '<H', 1),
                     (18, '<H', 62), (20, '<I', 0), (52, '<H', 63),
                     (32, '<Q', 0), (32, '<Q', 2**64 - 1),
                     (54, '<H', 32), (56, '<H', 0), (56, '<H', 129))
        for offset, encoding, value in mutations:
            with self.subTest(offset=offset, value=value), self.assertRaises(ValueError):
                ELF.verify_native_elf(changed(original, offset, encoding, value), 'arm64-v8a')
        for abi, content in (('x86_64', original), ('armeabi-v7a', original),
                             ('arm64-v8a', elf('armeabi-v7a'))):
            with self.subTest(abi=abi), self.assertRaisesRegex(ValueError, 'APK ABI'):
                ELF.verify_native_elf(content, abi)

    def test_truncated_tables_load_bounds_and_virtual_overflow_fail_closed(self):
        data = elf()
        cases = (b'not ELF', data[:15], data[:63], data[:119], data[:-1],
                 changed(data, 64 + 40, '<Q', 1),
                 changed(data, 64 + 16, '<Q', 2**64 - 1),
                 changed(data, 64, '<I', 4),
                 elf(programs=[program(file_size=0, memory_size=0)]))
        for content in cases:
            with self.subTest(size=len(content)), self.assertRaises(ValueError):
                ELF.verify_native_elf(content, 'arm64-v8a')
        with patch.object(ELF, 'MAX_NATIVE_LIBRARY_BYTES', len(data) - 1), \
             self.assertRaisesRegex(ValueError, 'oversized native ELF'):
            ELF.verify_native_elf(data, 'arm64-v8a')
        with patch.object(ELF, 'MAX_PROGRAM_TABLE_OFFSET', 63), \
             self.assertRaisesRegex(ValueError, 'program table'):
            ELF.verify_native_elf(data, 'arm64-v8a')

    def test_optional_section_tables_cannot_describe_truncated_or_out_of_bounds_data(self):
        original = elf() + bytes(64)
        data = changed(changed(changed(original, 40, '<Q', 512), 58, '<H', 64), 60, '<H', 1)
        ELF.verify_native_elf(data, 'arm64-v8a')
        for content in (data[:-1], changed(data, 60, '<H', 4097), changed(data, 62, '<H', 1)):
            with self.subTest(size=len(content)), self.assertRaisesRegex(ValueError, 'section table'):
                ELF.verify_native_elf(content, 'arm64-v8a')
        content = changed(changed(changed(data, 512 + 4, '<I', 1), 512 + 24, '<Q', len(data)),
                          512 + 32, '<Q', 1)
        with self.assertRaisesRegex(ValueError, 'section exceeds file bounds'):
            ELF.verify_native_elf(content, 'arm64-v8a')
        ELF.verify_native_elf(changed(content, 512 + 4, '<I', 8), 'arm64-v8a')

    def test_exclusive_virtual_end_at_address_space_boundary_is_valid(self):
        for abi, bits, alignment in (('arm64-v8a', 64, 16384), ('armeabi-v7a', 32, 4096)):
            for overrun in (0, 1):
                with self.subTest(abi=abi, overrun=overrun):
                    data = elf(abi, programs=[program(address=(1 << bits) - alignment,
                        memory_size=alignment + overrun, alignment=alignment)])
                    if overrun:
                        with self.assertRaisesRegex(ValueError, 'virtual address overflows'):
                            ELF.verify_native_elf(data, abi)
                    else:
                        ELF.verify_native_elf(data, abi)


class WireGuardNativeApkGateTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.apk = Path(temporary.name) / 'app.apk'

    def write_apk(self, files=None, *, compression=zipfile.ZIP_DEFLATED, duplicate=None):
        files = wireguard_files() if files is None else files
        with warnings.catch_warnings():
            warnings.filterwarnings('ignore', message='Duplicate name:', category=UserWarning)
            with zipfile.ZipFile(self.apk, 'w', compression=compression) as archive:
                for name, data in files.items():
                    archive.writestr(name, data)
                if duplicate:
                    archive.writestr(duplicate, files[duplicate])

    def run_apk(self, *, version=80, debug=False, abi=None, tree=MANIFEST):
        answers = iter([f"package: name='shop.pushok.flow' versionCode='{version}'" +
                        ('\napplication-debuggable' if debug else ''),
                        "uses-permission: name='android.permission.INTERNET'", tree])
        output = io.StringIO()
        with ExitStack() as stack:
            stack.enter_context(redirect_stdout(output))
            stack.enter_context(patch.object(APK.subprocess, 'run', side_effect=lambda *args, **kwargs:
                subprocess.CompletedProcess(args[0], 0, next(answers), '')))
            for name in ('check_qr_import_manifest', 'check_update_manifest', 'check_update_download_manifest'):
                stack.enter_context(patch.object(APK, name))
            gate = stack.enter_context(patch.object(APK, 'check_native_elf_libraries',
                                                   wraps=APK.check_native_elf_libraries))
            parser = stack.enter_context(patch.object(APK, 'verify_native_elf', wraps=APK.verify_native_elf))
            APK.check_apk(self.apk, 'fixture-aapt', abi)
            return output.getvalue(), gate, parser

    def test_active_versions_dispatch_once_and_report_32_bit_separately(self):
        self.write_apk()
        for version in (65, 80, 100):
            with self.subTest(version=version):
                output, gate, parser = self.run_apk(version=version)
                gate.assert_called_once_with(self.apk, None)
                self.assertEqual(parser.call_count, 15)
                self.assertIn('64-bit native ELF LOAD 16 KiB and GNU_RELRO checks passed: 10 libraries', output)
                self.assertEqual(output.count('32-bit ELF inventory (16 KiB not required)'), 5)
                self.assertEqual(output.count('minimum LOAD alignment=4096'), 3)

    def test_bad_elf_in_any_64_bit_library_cannot_hide_behind_valid_packaging(self):
        files = wireguard_files()
        for name in (name for name in files if '/armeabi-v7a/' not in name):
            with self.subTest(name=name):
                self.write_apk({**files, name: elf(name.split('/')[1], alignment=4096)})
                APK.check_compact_native_packaging(self.apk, MANIFEST, wireguard_only=True)
                with self.assertRaisesRegex(ValueError, name + '.*LOAD'):
                    self.run_apk()

    def test_additional_dependency_also_requires_valid_elf_and_relro(self):
        name = 'lib/x86_64/libfuture.so'
        for data in (b'not an ELF', elf('x86_64', programs=[program(), relro(0x4001)])):
            with self.subTest(data_size=len(data)):
                self.write_apk({**wireguard_files(), name: data})
                with self.assertRaisesRegex(ValueError, name):
                    self.run_apk()

    def test_jit_debug_without_aot_and_with_stored_libraries_still_checks_elf(self):
        files = wireguard_files(jit=True)
        self.write_apk(files, compression=zipfile.ZIP_STORED)
        output, gate, parser = self.run_apk(debug=True, tree=MANIFEST.replace(
            '    A: android:extractNativeLibs=(type 0x12)0xffffffff\n', ''))
        gate.assert_called_once()
        self.assertEqual(parser.call_count, 12)
        self.assertIn('checks passed: 8 libraries', output)
        self.write_apk(files)
        with self.assertRaisesRegex(ValueError, 'Required native library missing'):
            self.run_apk()
        self.write_apk({**files, 'lib/arm64-v8a/libflutter.so': b'not ELF'}, compression=zipfile.ZIP_STORED)
        with self.assertRaisesRegex(ValueError, 'libflutter.so'):
            self.run_apk(debug=True)

    def test_explicit_abi_retains_gate_and_universal_never_infers_a_missing_architecture(self):
        for abi in ABIS:
            with self.subTest(abi=abi):
                self.write_apk(wireguard_files(abis=(abi,)))
                _, gate, parser = self.run_apk(abi=abi)
                gate.assert_called_once_with(self.apk, abi)
                self.assertEqual(parser.call_count, 5)
                with self.assertRaisesRegex(ValueError, 'ABI set differs'):
                    APK.check_native_elf_libraries(self.apk)

    def test_machine_mismatch_and_malformed_32_bit_are_rejected(self):
        for name, contents in (('lib/x86_64/libapp.so', elf()),
                               ('lib/arm64-v8a/libflutter.so', elf('armeabi-v7a')),
                               ('lib/armeabi-v7a/libwg.so', b'not ELF')):
            with self.subTest(name=name):
                self.write_apk({**wireguard_files(), name: contents})
                with self.assertRaisesRegex(ValueError, name):
                    self.run_apk()

    def test_duplicates_and_unexpected_native_paths_fail_before_decompression(self):
        for name in ('lib/arm64-v8a/libapp.so', 'assets/notice.txt'):
            with self.subTest(duplicate=name):
                self.write_apk({**wireguard_files(), 'assets/notice.txt': b'notice'}, duplicate=name)
                with patch.object(zipfile.ZipFile, 'open') as opened, \
                     self.assertRaisesRegex(ValueError, 'Duplicate APK ZIP entries'):
                    APK.check_native_elf_libraries(self.apk)
                opened.assert_not_called()
        for name in ('lib/arm64-v8a/nested/libextra.so', 'lib/libextra.so', 'lib/x86/libextra.so'):
            with self.subTest(path=name):
                self.write_apk({**wireguard_files(), name: elf()})
                with self.assertRaisesRegex(ValueError, 'native library path|ABI set differs'):
                    APK.check_native_elf_libraries(self.apk)

    def test_oversized_metadata_and_inventory_fail_before_decompression(self):
        self.write_apk()
        original = self.apk.read_bytes()
        central = original.index(b'PK\x01\x02')
        self.apk.write_bytes(changed(original, central + 24, '<I', APK.MAX_NATIVE_LIBRARY_BYTES + 1))
        with patch.object(zipfile.ZipFile, 'open') as opened, \
             self.assertRaisesRegex(ValueError, 'oversized native ELF'):
            APK.check_native_elf_libraries(self.apk)
        opened.assert_not_called()
        self.apk.write_bytes(original)
        for limit in ('MAX_NATIVE_LIBRARIES', 'MAX_NATIVE_TOTAL_BYTES'):
            with self.subTest(limit=limit), patch.object(APK, limit, 1), \
                 patch.object(zipfile.ZipFile, 'open') as opened, self.assertRaises(ValueError):
                APK.check_native_elf_libraries(self.apk)
            opened.assert_not_called()

    def test_read_requests_are_bounded_and_crc_or_truncation_is_not_ignored(self):
        files = wireguard_files(abis=('arm64-v8a',))
        self.write_apk(files, compression=zipfile.ZIP_STORED)
        read = zipfile.ZipExtFile.read
        with patch.object(zipfile.ZipExtFile, 'read', autospec=True, side_effect=read) as reads:
            APK.check_native_elf_libraries(self.apk, 'arm64-v8a')
        self.assertEqual([call.args[1] for call in reads.call_args_list],
                         [len(files[name]) + 1 for name in sorted(files)])
        original = self.apk.read_bytes()
        central = original.index(b'PK\x01\x02')
        self.apk.write_bytes(changed(original, central + 24, '<I', 513))
        with self.assertRaisesRegex(ValueError, 'Truncated native ELF ZIP entry'):
            APK.check_native_elf_libraries(self.apk, 'arm64-v8a')
        damaged = bytearray(original)
        data_offset = 30 + struct.unpack_from('<H', original, 26)[0] + struct.unpack_from('<H', original, 28)[0]
        damaged[data_offset + 200] ^= 1
        for contents in (damaged, original[:-1]):
            with self.subTest(length=len(contents)):
                self.apk.write_bytes(contents)
                with self.assertRaises(ValueError):
                    APK.check_native_elf_libraries(self.apk, 'arm64-v8a')


if __name__ == '__main__':
    unittest.main()
