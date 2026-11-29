import {AbsoluteFill, interpolate, interpolateColors, spring, useCurrentFrame, useVideoConfig} from 'remotion';

const clamp = {extrapolateLeft: 'clamp', extrapolateRight: 'clamp'} as const;
const rows = ['TYPE', 'IN', 'MOTION'];

export function KineticTypo() {
  const frame = useCurrentFrame();
  const {fps} = useVideoConfig();
  const background = interpolateColors(frame, [0, 48, 54, 104, 111], [
    '#f5edce', '#f5edce', '#182820', '#182820', '#f75f39',
  ]);
  const ink = frame >= 52 && frame < 109 ? '#f5edce' : '#182820';

  return (
    <AbsoluteFill style={{background, color: ink, fontFamily: 'Arial, sans-serif', overflow: 'hidden'}}>
      <div style={{position: 'absolute', inset: 36, border: '1px solid currentColor'}} />
      <div style={{position: 'absolute', top: 68, left: 64, right: 64, display: 'flex', justifyContent: 'space-between', fontSize: 20, fontWeight: 800, letterSpacing: 4}}>
        <span>TYPE STUDY</span><span>01 / 03</span>
      </div>
      <div style={{position: 'absolute', top: 390, left: 54, right: 54}}>
        {rows.map((word, index) => {
          const arrival = spring({frame: frame - 3 - index * 7, fps, config: {damping: 13, stiffness: 125}});
          return (
            <div key={word} style={{overflow: 'hidden', borderBottom: '1px solid currentColor'}}>
              <div style={{
                fontSize: word === 'MOTION' ? 142 : 184,
                lineHeight: 0.94,
                letterSpacing: -10,
                fontWeight: 900,
                paddingBottom: 8,
                translate: `${interpolate(arrival, [0, 1], [index % 2 ? 350 : -350, 0])}px ${interpolate(arrival, [0, 1], [160, 0])}px`,
              }}>{word}</div>
            </div>
          );
        })}
      </div>
      <div style={{
        position: 'absolute', top: 238, right: 73, width: 126, height: 126, borderRadius: '50%',
        background: '#daff62', color: '#182820', display: 'grid', placeItems: 'center',
        fontSize: 22, fontWeight: 900, textAlign: 'center',
        rotate: `${interpolate(frame, [0, 150], [-20, 32])}deg`,
        translate: `0 ${Math.sin(frame / fps * Math.PI * 2) * 30}px`,
      }}>60 FPS</div>
      <div style={{position: 'absolute', bottom: 68, left: 64, right: 64, height: 12, border: '1px solid currentColor'}}>
        <div style={{width: `${interpolate(frame, [0, 149], [3, 100], clamp)}%`, height: '100%', background: ink}} />
      </div>
    </AbsoluteFill>
  );
}
