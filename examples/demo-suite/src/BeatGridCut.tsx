import {AbsoluteFill, Easing, Html5Audio, interpolate, staticFile, useCurrentFrame, useVideoConfig} from 'remotion';

const colors = [
  ['#142052', '#aad0ff', '#ff9e5f'],
  ['#421d44', '#f8b6e3', '#eaff6c'],
  ['#0e3838', '#b6fbdb', '#ffd585'],
];

export function BeatGridCut() {
  const frame = useCurrentFrame();
  const {fps} = useVideoConfig();
  // The original soundtrack has one kick every half-second.
  const beatFrames = fps / 2;
  const beat = Math.floor(frame / beatFrames);
  const pulse = 1 - (frame % beatFrames) / beatFrames;
  const [background, ink, accent] = colors[beat % colors.length];
  const zoom = interpolate(pulse, [0, 1], [0.96, 1.36], {easing: Easing.in(Easing.cubic)});
  const whip = pulse > 0.7 ? (pulse - 0.7) * 240 * (beat % 2 ? -1 : 1) : 0;

  return (
    <AbsoluteFill style={{background, color: ink, fontFamily: 'Arial, sans-serif', overflow: 'hidden'}}>
      <Html5Audio src={staticFile('beat-grid.mp3')} />
      <div style={{
        position: 'absolute', inset: '280px 25px', display: 'grid', gridTemplate: 'repeat(3, 1fr) / repeat(3, 1fr)',
        gap: 5, scale: zoom, translate: `${whip}px 0`, rotate: `${whip * 0.08}deg`,
      }}>
        {Array.from({length: 9}, (_, index) => (
          <div key={index} style={{
            position: 'relative', overflow: 'hidden', border: `1px solid ${ink}`,
            transform: `scale(${index % 3 === 1 ? -1 : 1}, ${Math.floor(index / 3) === 1 ? -1 : 1})`,
            background: `repeating-linear-gradient(135deg, ${background}, ${background} 15px, ${ink}38 16px, ${ink}38 17px)`,
          }}>
            <div style={{
              position: 'absolute', left: '50%', top: '50%', width: 138, height: 138,
              translate: '-50% -50%', rotate: `${frame * 1.6 + beat * 45}deg`,
              border: `24px double ${ink}`, boxSizing: 'border-box', borderRadius: beat % 2 ? '50%' : '16%',
            }} />
            <div style={{
              position: 'absolute', left: '50%', top: '50%', translate: '-50% -50%',
              width: 40, height: 40, background: accent, scale: 1 + pulse ** 3 * 0.75,
            }} />
          </div>
        ))}
      </div>
      <div style={{position: 'absolute', top: 67, left: 44, right: 44, display: 'flex', justifyContent: 'space-between', letterSpacing: 4, fontSize: 20, fontWeight: 800}}>
        <span>RHYTHM STUDY</span><span>03 / 03</span>
      </div>
      <div style={{position: 'absolute', left: 44, bottom: 133, fontSize: 93, fontWeight: 900, letterSpacing: -6}}>GRID CUT</div>
      <div style={{position: 'absolute', left: 48, right: 48, bottom: 80, display: 'flex', gap: 8}}>
        {Array.from({length: 6}, (_, index) => <div key={index} style={{flex: 1, height: 10, background: index === beat ? accent : ink, opacity: index === beat ? 1 : 0.3}} />)}
      </div>
    </AbsoluteFill>
  );
}
