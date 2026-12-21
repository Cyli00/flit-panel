export function parsePorts(value: string) {
  if (value.length > 1024) return null;
  const parts = value.split(",").map(part => part.trim());
  const ranges: [number, number][] = [];
  for (const part of parts) {
    if (!/^[1-9]\d{0,4}(-[1-9]\d{0,4})?$/.test(part)) return null;
    const [start, end = start] = part.split("-").map(Number);
    if (start > end || end > 65535) return null;
    ranges.push([start, end]);
  }
  ranges.sort(([a], [b]) => a - b);
  if (ranges.some(([start], i) => i > 0 && start <= ranges[i - 1][1])) return null;
  return {
    portRange: parts.join(","),
    portSta: ranges[0][0],
    portEnd: ranges[ranges.length - 1][1],
    includes: (port: number) => ranges.some(([start, end]) => port >= start && port <= end)
  };
}
