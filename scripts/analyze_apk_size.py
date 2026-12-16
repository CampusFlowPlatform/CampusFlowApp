"""仅用 Python 标准库审计 APK。体积使用十进制 MB。"""
import argparse
from collections import Counter, defaultdict
from pathlib import Path
from zipfile import ZipFile

MB = 1_000_000


def category(name):
    if name.startswith("lib/") and name.endswith(".so"):
        return "原生库"
    if name.endswith(".dex"):
        return "DEX"
    if name.startswith("assets/"):
        return "Assets"
    if name.startswith("res/") or name == "resources.arsc":
        return "资源"
    return "其他"


def audit(path):
    with ZipFile(path) as archive:
        entries = [item for item in archive.infolist() if not item.is_dir()]
    groups = defaultdict(list)
    sizes = {"APK": path.stat().st_size}
    duplicates = Counter(item.filename for item in entries)
    print(f"\n{path}  {sizes['APK']/MB:.4f} MB ({sizes['APK']} 字节)")
    print("重复路径", [name for name, count in duplicates.items() if count > 1])
    for item in entries:
        kind = category(item.filename)
        groups[kind].append(item)
        if kind == "原生库":
            groups["ABI " + item.filename.split("/")[1]].append(item)
            method = {0: "未压缩", 8: "Deflate"}.get(item.compress_type, item.compress_type)
            print(f"{item.filename}  {method}  {item.file_size} → {item.compress_size} B")
    print("分类（ABI 为原生库子项）   包内 MB / 解压 MB")
    groups["全部条目（不含封装）"] = entries
    for key, members in sorted(groups.items()):
        sizes[key] = sum(item.compress_size for item in members)
        raw = sum(item.file_size for item in members)
        print(f"{key}  {sizes[key]/MB:.4f} / {raw/MB:.4f}")
    print("包内最大的 20 个文件（MB）")
    for item in sorted(entries, key=lambda e: e.compress_size, reverse=True)[:20]:
        print(f"{item.compress_size/MB:9.4f}  {item.filename}")
    return sizes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="*", type=Path, help="一个 APK，或依次传入基准包和新包")
    parser.add_argument("--max-mb", type=float, help="新包体积上限")
    parser.add_argument("--max-growth", type=float, help="相对基准最大增长百分比")
    args = parser.parse_args()
    if len(args.files) > 2 or (args.max_growth is not None and len(args.files) != 2):
        parser.error("对比需要两个 APK")
    root = Path(__file__).resolve().parents[1] / "app/build/outputs/apk"
    paths = args.files or sorted(root.glob("*/*.apk"))
    if not paths:
        parser.error("未找到 APK，请先构建")
    reports = [audit(path) for path in paths]
    failed = False
    if len(args.files) == 2:
        old, new = reports
        print("\n与基准相比（负值表示缩小）")
        for key in sorted(old.keys() | new.keys()):
            delta = new.get(key, 0) - old.get(key, 0)
            rate = f"{100*delta/old[key]:+.2f}%" if old.get(key) else "新增"
            print(f"{key}  {delta/MB:+.4f} MB  {rate}")
        growth = 100 * (new["APK"] - old["APK"]) / old["APK"]
        failed = args.max_growth is not None and growth > args.max_growth
        reports = [new]
    if args.max_mb is not None:
        failed |= any(report["APK"] > args.max_mb * MB for report in reports)
    if failed:
        print("体积超过回归阈值")
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
