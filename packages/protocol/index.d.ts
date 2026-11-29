export declare const DEFAULT_HOST: "127.0.0.1";
export declare const DEFAULT_PORT: 9797;
export declare const DEFAULT_BRIDGE_PORT: 3001;
export declare const PROTOCOL_VERSION: "1.0";

export declare const ANDROID_PACKAGE: "com.remotion.gpubridge";
export declare const ANDROID_MAIN_ACTIVITY: string;
export declare const ANDROID_RENDER_OUTPUT_DIR: string;
export declare const BRIDGE_TOKEN_HEADER: "X-Bridge-Token";

export type CaptureMode = "auto" | "virtual_display" | "pixel_copy";
export type VideoCodec = "h264" | "hevc";

export type JobState =
  | "idle"
  | "preparing"
  | "rendering"
  | "finalizing"
  | "completed"
  | "failed"
  | "cancelled";

export type SseEventName =
  | "job.started"
  | "job.progress"
  | "job.completed"
  | "job.published"
  | "job.failed"
  | "job.cancelled";

export declare const DEEP_LINKS: Readonly<{
  wakeBackground: string;
  wakeForeground: string;
  preview: (url: string, title?: string) => string;
}>;

export declare const ENDPOINTS: Readonly<{
  health: "/health";
  device: "/device";
  preview: "/preview";
  render: "/render";
  status: "/status";
  events: "/events";
  cancel: "/cancel";
  job: (jobId: string) => string;
  jobCancel: (jobId: string) => string;
  jobPublish: (jobId: string) => string;
  jobCache: (jobId: string) => string;
  renderOutput: (jobId: string) => string;
  renderPublish: (jobId: string) => string;
  renderCache: (jobId: string) => string;
  artifact: (jobId: string) => string;
}>;

export declare const CAPTURE_MODES: readonly CaptureMode[];
export declare const VIDEO_CODECS: readonly VideoCodec[];

export declare const JOB_STATES: Readonly<{
  IDLE: "idle";
  PREPARING: "preparing";
  RENDERING: "rendering";
  FINALIZING: "finalizing";
  COMPLETED: "completed";
  FAILED: "failed";
  CANCELLED: "cancelled";
}>;

export declare const SSE_EVENTS: Readonly<{
  JOB_STARTED: "job.started";
  JOB_PROGRESS: "job.progress";
  JOB_COMPLETED: "job.completed";
  JOB_FAILED: "job.failed";
  JOB_CANCELLED: "job.cancelled";
}>;

export interface HealthResponse {
  ok: boolean;
  protocolVersion: string;
  state: JobState;
  appVersion?: string;
  authRequired?: boolean;
  activeJobId?: string | null;
  uptimeMs?: number;
  version?: string;
  uptimeSec?: number;
  developer?: string;
  instagram?: string;
  github?: string;
}

export interface HardwareEncoderInfo {
  name: string;
  mimeType: string;
  hardwareAccelerated: boolean;
  maxWidth?: number;
  maxHeight?: number;
  maxFrameRate?: number;
}

export interface DeviceInfoResponse {
  manufacturer?: string;
  model?: string;
  device?: string;
  androidVersion?: string;
  sdkInt?: number;
  gpuVendor?: string;
  gpuRenderer?: string;
  webViewVersion?: string;
  encoders?: HardwareEncoderInfo[];
  h264Encoder?: string | null;
  hevcEncoder?: string | null;
  thermalStatus?: string;
  freeStorageBytes?: number;
  outputDirectory?: string;
  developer?: string;
  instagram?: string;
  github?: string;
}

export interface PreviewRequest {
  url: string;
  title?: string;
  fullscreen?: boolean;
  width?: number;
  height?: number;
}

export interface PreviewResponse {
  ok: boolean;
  url: string;
  title?: string;
  fullscreen?: boolean;
}

export interface RenderRequest {
  url: string;
  compositionId: string;
  width: number;
  height: number;
  fps: number;
  totalFrames: number;
  codec?: VideoCodec;
  bitrate?: number;
  captureMode?: CaptureMode;
  outputFilename?: string;
  publishToGallery?: boolean;
  inputProps?: Record<string, unknown>;
  timeoutPerFrameMs?: number;
}

export interface RenderAcceptedResponse {
  ok?: boolean;
  jobId: string;
  state?: JobState;
  outputPath?: string;
  downloadUrl?: string;
}

export interface JobStatus {
  jobId?: string | null;
  state: JobState;
  compositionId?: string;
  captureMode?: CaptureMode | string;
  codec?: VideoCodec | string;
  width?: number;
  height?: number;
  fps?: number;
  frame?: number;
  totalFrames?: number;
  pct?: number;
  fpsRate?: number;
  avgFrameMs?: number;
  elapsedMs?: number;
  etaSec?: number;
  outputPath?: string | null;
  contentUri?: string | null;
  downloadUrl?: string | null;
  publishedToGallery?: boolean;
  finalVideoReady?: boolean;
  hasAudio?: boolean;
  error?: string | null;
}

export interface BridgeInitConfig {
  compositionId?: string;
  width?: number;
  height?: number;
  fps?: number;
  totalFrames?: number;
  mode?: "render" | "preview";
  inputProps?: Record<string, unknown>;
  timeoutPerFrameMs?: number;
}

export interface BridgeInitResult {
  ok: boolean;
  version: string;
  mode: "render" | "preview";
  compositionId: string | null;
  compositions: string[];
  width: number;
  height: number;
  fps: number;
  totalFrames: number;
  hasNativeRemotion: boolean;
  hasPlayerRef: boolean;
  readyAt: number;
}

export interface FrameReadyStats {
  frame: number;
  elapsedMs: number;
  delayRenderWaitMs: number;
  decodedImages: number;
  readyVideos: number;
  scrubbedAnimations: number;
  webglFlushed: number;
  timedOut: boolean;
  method: "native" | "player" | "event";
}

export declare function buildBaseUrl(opts?: { host?: string; port?: number }): string;
export declare function parseBitrate(value: string | number | undefined, fallback?: number): number;
