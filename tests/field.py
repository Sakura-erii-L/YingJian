"""Generate blank trial logs or summarize completed logs. No network or dependencies."""
import collections, csv, math, sys
from pathlib import Path
fields='组别 设备 照片编号 类别 角度 尺寸 表面 光照 结果 锁定毫秒 首帧毫秒 预览帧率 四角误差百分数 网盘 备注'.split()
def plan():
    for name,devices,pictures,angles in [('预试',2,20,[0]),('标准',3,100,[0,20,35])]:
        for d in range(1,devices+1):
            for p in range(1,pictures+1):
                for a in angles:
                    yield [name,'手机'+str(d),f'P{p:03}',('人像','风景','插画','连拍','弱纹理')[(p-1)%5],a,3 if p%2 else 6,('亮面','哑光')[(p-1)//2%2],'均匀']
    for i in range(1000):
        yield ['负样本','手机'+str(i%3+1),f'N{i+1:04}',('未入库','相似照片')[i%2]]
    for i in range(100):
        yield ['冷启动','手机'+str(i%3+1),f'P{i+1:03}']
def percentile(seq,n):
    if not seq:return '—'
    return round(sorted(seq)[math.ceil(len(seq)*n/100)-1],2)
def report(rows):
    done=[r for r in rows if r['结果'].strip()]
    wrong=sum(r['结果']=='误播' for r in done)
    print(f'记录 {len(done)}/{len(rows)}，误播 {wrong}，失败或超时 {sum(r["结果"] in ("失败","超时") for r in done)}')
    if not done:return
    assert all(r['结果'] in ('正确','拒识','误播','失败','超时') for r in done),'结果须选 正确/拒识/误播/失败/超时'
    if rows[0]['组别'] in ('标准','预试'):
        fast=sum(r['结果']=='正确' and bool(r['锁定毫秒']) and 0<=float(r['锁定毫秒'])<=2000 for r in done)
        print(f'正确且两秒内锁定 {fast}/{len(done)} ({100*fast/len(done):.1f}%)')
    for key in ['首帧毫秒','四角误差百分数','预览帧率']:
        nums=[float(r[key]) for r in done if r['结果']=='正确' and r[key]]
        if nums: print(key,'样本数',len(nums),'P95' if key!='预览帧率' else '最低',percentile(nums,95) if key!='预览帧率' else min(nums))
if __name__=='__main__':
    if len(sys.argv)==1:
        path=Path('field.csv')
        with path.open('x',encoding='utf-8-sig',newline='') as out:
            w=csv.writer(out);w.writerow(fields)
            for row in plan():w.writerow(row+['']*(len(fields)-len(row)))
        print('已生成空白记录表',path)
    else:
        groups=collections.defaultdict(list)
        with open(sys.argv[1],encoding='utf-8-sig',newline='') as f:
            for r in csv.DictReader(f):
                groups[r['组别']].append(r)
                if r['组别']=='标准':
                    for k in ['设备','类别']:groups['标准 / '+r[k]].append(r)
        for k,rows in groups.items():
            print(k,end='  ');report(rows)
