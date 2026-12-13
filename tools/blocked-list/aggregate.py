import ipaddress,sys,collections
def load(files):
    v=[]
    for f in files:
        for l in open(f):
            l=l.strip()
            if not l or l.startswith('#'): continue
            try:
                n=ipaddress.ip_network(l,strict=False)
                if n.version==4: v.append(n)
            except ValueError: pass
    return v
def agg(nets,base=24,top=16,need=2):
    cur=set(n.supernet(new_prefix=base) if n.prefixlen>base else n for n in nets)
    cur=set(ipaddress.collapse_addresses(cur))
    for p in range(base-1,top-1,-1):
        groups=collections.defaultdict(list)
        for n in cur:
            if n.prefixlen>p: groups[n.supernet(new_prefix=p)].append(n)
        for parent,ch in groups.items():
            if len(ch)>=need:
                for c in ch: cur.discard(c)
                cur.add(parent)
        cur=set(ipaddress.collapse_addresses(cur))
    return sorted(cur)
if __name__=='__main__':
    nets=load(sys.argv[2:])
    for need in (2,3):
        r=agg(nets,need=need)
        print(need,len(r),round(sum(c.num_addresses for c in r)/2**32*100,2),file=sys.stderr)
    r=agg(nets,need=int(sys.argv[1]))
    print("\n".join(str(c) for c in r))
