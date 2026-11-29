import {Composition} from 'remotion';
import {KineticTypo} from './KineticTypo';
import {Neon3DCard} from './Neon3DCard';
import {BeatGridCut} from './BeatGridCut';

export function RemotionRoot() {
  return (
    <>
      <Composition id="Demo1-KineticTypo" component={KineticTypo} width={720} height={1280} fps={60} durationInFrames={150} />
      <Composition id="Demo2-Neon3DCard" component={Neon3DCard} width={720} height={1280} fps={60} durationInFrames={180} />
      <Composition id="Demo3-BeatGridCut" component={BeatGridCut} width={720} height={1280} fps={60} durationInFrames={180} />
    </>
  );
}
