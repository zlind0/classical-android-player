import { useState } from "react";

const defaultCover = new URL("../../../app/src/main/res/drawable/default_cover.webp", import.meta.url).href;

interface CoverProps {
  src: string | null;
  size?: number;
  radius?: number;
  className?: string;
  alt?: string;
}

export function Cover({ src, size = 44, radius = 8, className = "", alt = "" }: CoverProps) {
  const [failedSrc, setFailedSrc] = useState<string | null>(null);
  const cover = src && src !== failedSrc ? src : defaultCover;
  return (
    <span
      className={`cover ${className}`}
      style={{ width: size, height: size, borderRadius: radius }}
    >
      <img
        src={cover}
        alt={alt}
        loading="lazy"
        onError={cover === defaultCover ? undefined : () => setFailedSrc(src)}
      />
    </span>
  );
}
