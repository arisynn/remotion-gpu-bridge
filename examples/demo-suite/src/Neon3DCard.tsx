import {AbsoluteFill, interpolate, useCurrentFrame, useVideoConfig} from 'remotion';

export function Neon3DCard() {
  const frame = useCurrentFrame();
  const {durationInFrames} = useVideoConfig();
  const phase = frame / durationInFrames * 2 * Math.PI;

  return (
    <AbsoluteFill style={{
      background: 'radial-gradient(ellipse at 50% 40%, #392179, #13152d 64%, #111427)',
      color: '#eafff9', fontFamily: 'Arial, sans-serif', overflow: 'hidden',
    }}>
      <div style={{position: 'absolute', inset: 36, border: '1px solid #79699c', borderRadius: 12}} />
      <div style={{position: 'absolute', top: 69, left: 62, right: 62, display: 'flex', justifyContent: 'space-between', letterSpacing: 4, fontSize: 20}}>
        <span>NEON STUDY</span><span>02 / 03</span>
      </div>
      <AbsoluteFill style={{
        display: 'grid', placeItems: 'center', perspective: 1050,
        scale: interpolate(Math.cos(phase), [-1, 1], [0.93, 1.03]),
      }}>
        <div style={{
          width: 450, height: 660, borderRadius: 42, padding: 35, boxSizing: 'border-box',
          border: '2px solid #aefdf5',
          background: 'linear-gradient(145deg, #242657 0%, #512884 52%, #1c204c 100%)',
          boxShadow: '0 28px 80px #090d21, 0 0 44px #6bf7e751, inset 0 0 36px #7ef9f02b',
          transform: `translateY(${Math.sin(phase) * 30}px) rotateX(${Math.sin(phase) * 16}deg) rotateY(${Math.cos(phase) * 24}deg)`,
        }}>
          <div style={{fontSize: 21, fontWeight: 700, letterSpacing: 7, color: '#a4fcf0'}}>ORBITAL</div>
          <svg viewBox="0 0 360 360" style={{width: '100%', height: 384}} aria-hidden="true">
            <circle cx="180" cy="180" r="164" fill="none" stroke="#977cce" strokeWidth="2" strokeDasharray="10 8" />
            <ellipse cx="180" cy="180" rx="165" ry="77" fill="none" stroke="#b9fbff" strokeWidth="2" transform={`rotate(${frame * 2},180,180)`} />
            <path d="M180 48 Q192 168 312 180 Q192 192 180 312 Q168 192 48 180 Q168 168 180 48Z"
              fill="#a6fff0" stroke="#f3fffe" strokeWidth="3" transform={`rotate(${frame * -2},180,180)`} />
            <circle cx="180" cy="180" r="23" fill="#2e2062" />
          </svg>
          <div style={{fontSize: 60, fontWeight: 900, letterSpacing: -3}}>Y / X</div>
          <div style={{height: 1, marginTop: 20, background: '#8cdcd2'}} />
        </div>
      </AbsoluteFill>
      <div style={{position: 'absolute', bottom: 68, left: 62, fontSize: 18, letterSpacing: 4, color: '#b9c6ff'}}>PERSPECTIVE / ROTATION</div>
    </AbsoluteFill>
  );
}
