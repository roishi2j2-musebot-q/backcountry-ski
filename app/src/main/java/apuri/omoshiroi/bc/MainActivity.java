// SPDX-License-Identifier: GPL-3.0-or-later
package apuri.omoshiroi.bc;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * バックカントリー
 *
 * ゲレンデの外、誰も滑っていない斜面を滑り降りるゲーム。
 * 後ろからは雪崩が迫ってくる。木と岩を避け、旗を集め、
 * ジャンプしてバックフリップを決めながら、できるだけ遠くまで逃げる。
 *
 * 権限は一切使わない。ネットワークもストレージ権限も不要で、
 * ハイスコアはアプリ専用領域の SharedPreferences にだけ保存する。
 */
public class MainActivity extends Activity {

    private GameView gameView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            gameView = new GameView(this);
            setContentView(gameView);
            hideSystemBars();
        } catch (Throwable t) {
            // 起動直後に落ちるのが一番つまらないので、最低限の画面は出す
            android.widget.TextView tv = new android.widget.TextView(this);
            tv.setText("バックカントリー\n起動に失敗しました: " + t);
            tv.setTextColor(Color.WHITE);
            tv.setBackgroundColor(Color.rgb(14, 42, 71));
            setContentView(tv);
        }
    }

    private void hideSystemBars() {
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        if (gameView != null) gameView.resume();
    }

    @Override
    protected void onPause() {
        if (gameView != null) gameView.pause();
        super.onPause();
    }

    // ------------------------------------------------------------------

    static class Particle {
        float x, y, vx, vy, life, maxLife, size;
        int color;
    }

    static class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable {
        // 状態
        private static final int STATE_TITLE = 0;
        private static final int STATE_PLAYING = 1;
        private static final int STATE_GAMEOVER = 2;

        private static final float GRAVITY = 1500f;      // 仮想座標系での重力
        private static final float VIRTUAL_H = 540f;     // 仮想画面の高さ

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Random random = new Random(12345);
        private final List<Particle> particles = new ArrayList<Particle>();
        private final SharedPreferences prefs;

        private Thread thread;
        private volatile boolean running = false;
        private int state = STATE_TITLE;

        // スキーヤー
        private float x, y;            // ワールド座標
        private float vx, vy;          // 空中での速度
        private float speed;           // 雪面に沿った速度
        private float angle;           // 姿勢（ラジアン、雪面方向が基準ではなく絶対角）
        private float angularVel;
        private float totalRotation;   // 空中での累計回転
        private boolean grounded = true;
        private float charge;          // ジャンプのため具合 0..1
        private boolean charging = false;
        private boolean braking = false;
        private float crashTimer = 0f;
        private float invincibleTimer = 0f;
        private float airTime = 0f;

        // 雪崩
        private float avalancheX;
        private float avalancheSpeed;

        // スコア
        private int score;
        private int bestScore;
        private int bestDistance;
        private int flags;
        private int combo;
        private float messageTimer = 0f;
        private String message = "";
        private float stateTimer = 0f;
        private float elapsed = 0f;

        // 入力
        private boolean touchDown = false;
        private float touchX = 0f;

        // 降雪（画面座標）
        private final float[] snowX = new float[90];
        private final float[] snowY = new float[90];
        private final float[] snowS = new float[90];

        private ToneGenerator tone;

        GameView(Context context) {
            super(context);
            getHolder().addCallback(this);
            setFocusable(true);
            prefs = context.getSharedPreferences("bc", Context.MODE_PRIVATE);
            bestScore = prefs.getInt("bestScore", 0);
            bestDistance = prefs.getInt("bestDistance", 0);
            for (int i = 0; i < snowX.length; i++) {
                snowX[i] = random.nextFloat();
                snowY[i] = random.nextFloat();
                snowS[i] = 0.5f + random.nextFloat();
            }
            resetRun();
            state = STATE_TITLE;
        }

        // ---------------- 地形 ----------------

        /** 斜面の高さ（ワールドY、下が正）。右へ行くほど下る。 */
        private float groundY(float wx) {
            return wx * 0.40f
                    + 95f * (float) Math.sin(wx * 0.0038f)
                    + 55f * (float) Math.sin(wx * 0.0105f + 1.7f)
                    + 22f * (float) Math.sin(wx * 0.027f + 0.6f);
        }

        private float groundSlope(float wx) {
            float e = 6f;
            return (groundY(wx + e) - groundY(wx - e)) / (2f * e);
        }

        // ---------------- 障害物（決定的生成） ----------------

        private static final int OB_NONE = 0;
        private static final int OB_TREE = 1;
        private static final int OB_ROCK = 2;
        private static final int OB_FLAG = 3;
        private static final int OB_POWDER = 4;

        private int hash(int n) {
            int h = (int) (n * 2654435761L);
            h ^= h >>> 13;
            h *= 0x5bd1e995;
            h ^= h >>> 15;
            return h & 0x7fffffff;
        }

        /** セグメント i の障害物種別。序盤は安全地帯。 */
        private int obstacleType(int i) {
            if (i < 3) return OB_NONE;
            int r = hash(i) % 100;
            if (r < 26) return OB_TREE;
            if (r < 40) return OB_ROCK;
            if (r < 58) return OB_FLAG;
            if (r < 70) return OB_POWDER;
            return OB_NONE;
        }

        private float obstacleX(int i) {
            return i * 430f + 140f + (hash(i * 7 + 1) % 180);
        }

        private int lastObstacleIndex = -1;
        private int lastFlagIndex = -1;

        // ---------------- ゲーム進行 ----------------

        private void resetRun() {
            x = 0f;
            y = groundY(0f);
            vx = 0f;
            vy = 0f;
            speed = 260f;
            angle = (float) Math.atan(groundSlope(0f));
            angularVel = 0f;
            totalRotation = 0f;
            grounded = true;
            charge = 0f;
            charging = false;
            braking = false;
            crashTimer = 0f;
            invincibleTimer = 0f;
            airTime = 0f;
            avalancheX = -1050f;
            avalancheSpeed = 300f;
            score = 0;
            flags = 0;
            combo = 0;
            message = "";
            messageTimer = 0f;
            elapsed = 0f;
            lastObstacleIndex = -1;
            lastFlagIndex = -1;
            particles.clear();
        }

        private void startGame() {
            resetRun();
            state = STATE_PLAYING;
            stateTimer = 0f;
            showMessage("ドロップイン！");
            beep(ToneGenerator.TONE_PROP_ACK, 120);
        }

        private void gameOver() {
            state = STATE_GAMEOVER;
            stateTimer = 0f;
            int dist = distanceMeters();
            if (score > bestScore) bestScore = score;
            if (dist > bestDistance) bestDistance = dist;
            try {
                prefs.edit().putInt("bestScore", bestScore)
                        .putInt("bestDistance", bestDistance).apply();
            } catch (Throwable ignored) {
            }
            beep(ToneGenerator.TONE_PROP_NACK, 400);
        }

        private int distanceMeters() {
            return Math.max(0, (int) (x / 50f));
        }

        private void showMessage(String m) {
            message = m;
            messageTimer = 1.6f;
        }

        private void beep(int toneType, int ms) {
            try {
                if (tone == null) {
                    tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 45);
                }
                tone.startTone(toneType, ms);
            } catch (Throwable ignored) {
            }
        }

        private void spray(int n, float spread, int color) {
            for (int i = 0; i < n; i++) {
                Particle p = new Particle();
                p.x = x - 10f + random.nextFloat() * 20f;
                p.y = y - 2f;
                p.vx = -speed * 0.35f + (random.nextFloat() - 0.5f) * spread;
                p.vy = -60f - random.nextFloat() * 160f;
                p.maxLife = p.life = 0.45f + random.nextFloat() * 0.5f;
                p.size = 2f + random.nextFloat() * 4.5f;
                p.color = color;
                particles.add(p);
            }
            while (particles.size() > 420) particles.remove(0);
        }

        private void crash(String why) {
            if (crashTimer > 0f || invincibleTimer > 0f) return;
            crashTimer = 1.15f;
            invincibleTimer = 2.2f;
            combo = 0;
            speed *= 0.22f;
            vx *= 0.25f;
            vy = Math.min(vy, 0f);
            score = Math.max(0, score - 150);
            showMessage(why);
            spray(46, 320f, Color.WHITE);
            beep(ToneGenerator.TONE_PROP_NACK, 220);
        }

        private void update(float dt) {
            elapsed += dt;
            stateTimer += dt;
            if (messageTimer > 0f) messageTimer -= dt;
            if (invincibleTimer > 0f) invincibleTimer -= dt;

            // 降雪
            for (int i = 0; i < snowX.length; i++) {
                snowY[i] += dt * 0.06f * snowS[i];
                snowX[i] -= dt * 0.015f * snowS[i];
                if (snowY[i] > 1f) { snowY[i] = 0f; snowX[i] = random.nextFloat(); }
                if (snowX[i] < 0f) snowX[i] += 1f;
            }

            // パーティクル
            Iterator<Particle> it = particles.iterator();
            while (it.hasNext()) {
                Particle p = it.next();
                p.life -= dt;
                if (p.life <= 0f) { it.remove(); continue; }
                p.vy += GRAVITY * 0.55f * dt;
                p.x += p.vx * dt;
                p.y += p.vy * dt;
            }

            if (state != STATE_PLAYING) {
                // タイトル画面でも斜面をゆっくり流す
                if (state == STATE_TITLE) {
                    x += 90f * dt;
                    y = groundY(x);
                    angle = (float) Math.atan(groundSlope(x));
                    avalancheX = x - 1050f;
                }
                return;
            }

            boolean wantCharge = touchDown && !braking;
            charging = wantCharge && grounded && crashTimer <= 0f;
            if (charging) {
                charge = Math.min(1f, charge + dt * 1.7f);
            }

            if (crashTimer > 0f) {
                crashTimer -= dt;
                angle += dt * 7f; // 転がる
                speed = Math.max(60f, speed - 500f * dt);
                x += speed * 0.55f * dt;
                y = groundY(x);
                grounded = true;
                if (crashTimer <= 0f) {
                    angle = (float) Math.atan(groundSlope(x));
                    speed = Math.max(speed, 240f);
                }
            } else if (grounded) {
                float slope = groundSlope(x);
                float theta = (float) Math.atan(slope);
                // 重力の斜面方向成分
                float accel = GRAVITY * slope / (float) Math.sqrt(1f + slope * slope);
                // 空気抵抗と雪の抵抗。しゃがむ（ためる）と少し速く、ブレーキで大きく減速
                float drag = charging ? 0.00016f : 0.00030f;
                accel -= drag * speed * speed;
                accel -= 26f; // 雪の転がり抵抗
                if (braking) accel -= 620f;
                speed += accel * dt;
                speed = clamp(speed, 90f, 980f);

                float tangentX = (float) Math.cos(theta);
                float tangentY = (float) Math.sin(theta);
                float newX = x + speed * tangentX * dt;
                float predictedY = y + speed * tangentY * dt;
                float newGroundY = groundY(newX);

                if (predictedY < newGroundY - 7f && speed > 330f) {
                    // 尾根を飛び出す
                    grounded = false;
                    airTime = 0f;
                    totalRotation = 0f;
                    angularVel = 0f;
                    vx = speed * tangentX;
                    vy = speed * tangentY;
                    x = newX;
                    y = predictedY;
                } else {
                    x = newX;
                    y = newGroundY;
                    angle = theta;
                }

                if (speed > 380f && random.nextFloat() < 0.75f) {
                    spray(braking ? 5 : 2, braking ? 260f : 120f, Color.WHITE);
                }
            } else {
                // 空中
                airTime += dt;
                vy += GRAVITY * dt;
                vx *= (1f - 0.06f * dt);
                x += vx * dt;
                y += vy * dt;

                if (touchDown && !braking) {
                    // 押している間、バックフリップ方向に回る
                    angularVel = Math.max(angularVel - 11f * dt, -6.4f);
                } else {
                    angularVel *= (1f - 2.2f * dt);
                }
                float dAngle = angularVel * dt;
                angle += dAngle;
                totalRotation += dAngle;

                float gy = groundY(x);
                if (y >= gy && vy > 0f) {
                    y = gy;
                    land();
                }
            }

            checkObstacles();

            // 雪崩: 時間とともに速くなる。離れすぎたら少し追いつき、近づきすぎたら少し緩む
            float gap = x - avalancheX;
            float target = 330f + elapsed * 3.4f;
            target = Math.min(target, 860f);
            if (gap > 1150f) target += (gap - 1150f) * 0.55f;
            if (gap < 420f) target -= (420f - gap) * 0.35f;
            avalancheSpeed += (target - avalancheSpeed) * Math.min(1f, dt * 0.8f);
            avalancheX += avalancheSpeed * dt;
            if (avalancheX > x - 26f) {
                avalancheX = x - 10f;
                spray(70, 420f, Color.WHITE);
                gameOver();
                return;
            }

            score += (int) (speed * dt * 0.02f);
        }

        private void land() {
            float slope = groundSlope(x);
            float theta = (float) Math.atan(slope);
            float diff = normalizeAngle(angle - theta);
            int flips = (int) Math.round(Math.abs(totalRotation) / (2f * Math.PI));
            grounded = true;
            charge = 0f;
            charging = false;

            // 着地速度は斜面方向成分
            float tangentSpeed = vx * (float) Math.cos(theta) + vy * (float) Math.sin(theta);
            speed = clamp(Math.abs(tangentSpeed), 150f, 980f);

            if (Math.abs(diff) > 0.72f) {
                angle = theta;
                crash("着地失敗！");
                return;
            }
            angle = theta;
            spray(18, 200f, Color.WHITE);
            if (flips >= 1) {
                combo++;
                int pts = flips * 500 * Math.max(1, combo);
                score += pts;
                showMessage(flips + "回転バックフリップ！ +" + pts);
                beep(ToneGenerator.TONE_PROP_ACK, 180);
            } else if (airTime > 0.85f) {
                score += 120;
                showMessage("ビッグエア！ +120");
                beep(ToneGenerator.TONE_PROP_BEEP, 110);
            }
            airTime = 0f;
            totalRotation = 0f;
            angularVel = 0f;
        }

        private void checkObstacles() {
            int i = (int) Math.floor(x / 430f);
            for (int k = i - 1; k <= i + 1; k++) {
                if (k < 0) continue;
                int type = obstacleType(k);
                if (type == OB_NONE) continue;
                float ox = obstacleX(k);
                float dx = Math.abs(x - ox);
                float heightAboveGround = groundY(x) - y; // 空中なら正

                if (type == OB_FLAG) {
                    if (dx < 34f && heightAboveGround < 130f && lastFlagIndex != k) {
                        lastFlagIndex = k;
                        flags++;
                        combo++;
                        int pts = 200 * Math.max(1, Math.min(combo, 5));
                        score += pts;
                        showMessage("旗ゲット！ +" + pts);
                        spray(14, 160f, Color.rgb(255, 209, 102));
                        beep(ToneGenerator.TONE_PROP_BEEP, 90);
                    }
                } else if (type == OB_POWDER) {
                    if (dx < 70f && grounded && lastObstacleIndex != k) {
                        lastObstacleIndex = k;
                        speed = Math.min(980f, speed + 190f);
                        score += 100;
                        showMessage("パウダー！ 加速 +100");
                        spray(30, 240f, Color.WHITE);
                        beep(ToneGenerator.TONE_PROP_ACK, 100);
                    }
                } else if (type == OB_TREE) {
                    if (dx < 24f && heightAboveGround < 92f && crashTimer <= 0f) {
                        crash("木に激突！");
                    }
                } else if (type == OB_ROCK) {
                    if (dx < 30f && heightAboveGround < 40f && crashTimer <= 0f) {
                        crash("岩に激突！");
                    }
                }
            }
        }

        private float normalizeAngle(float a) {
            while (a > Math.PI) a -= 2f * Math.PI;
            while (a < -Math.PI) a += 2f * Math.PI;
            return a;
        }

        private float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        // ---------------- 入力 ----------------

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            try {
                int action = event.getActionMasked();
                float w = Math.max(1, getWidth());
                if (action == MotionEvent.ACTION_DOWN
                        || action == MotionEvent.ACTION_POINTER_DOWN) {
                    touchDown = true;
                    touchX = event.getX(event.getActionIndex());
                    braking = touchX < w * 0.30f;
                    if (state == STATE_TITLE) {
                        startGame();
                        touchDown = false;
                        braking = false;
                    } else if (state == STATE_GAMEOVER && stateTimer > 0.7f) {
                        startGame();
                        touchDown = false;
                        braking = false;
                    }
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (event.getPointerCount() > 0) {
                        touchX = event.getX(0);
                        braking = touchX < w * 0.30f;
                    }
                } else if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_POINTER_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    boolean wasCharging = charging;
                    touchDown = false;
                    braking = false;
                    if (state == STATE_PLAYING && grounded && crashTimer <= 0f
                            && (wasCharging || charge > 0.05f)) {
                        // ためて離すとジャンプ
                        float theta = (float) Math.atan(groundSlope(x));
                        float jump = 330f + charge * 520f;
                        vx = speed * (float) Math.cos(theta);
                        vy = speed * (float) Math.sin(theta) - jump;
                        grounded = false;
                        airTime = 0f;
                        totalRotation = 0f;
                        angularVel = 0f;
                        spray(16, 180f, Color.WHITE);
                        beep(ToneGenerator.TONE_PROP_BEEP, 70);
                    }
                    charge = 0f;
                    charging = false;
                }
            } catch (Throwable ignored) {
            }
            return true;
        }

        // ---------------- 描画 ----------------

        private void drawFrame(Canvas canvas) {
            int w = canvas.getWidth();
            int h = canvas.getHeight();
            if (w <= 0 || h <= 0) return;
            float scale = h / VIRTUAL_H;
            float vw = w / scale;

            // 空
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    Color.rgb(38, 92, 150), Color.rgb(178, 220, 245),
                    Shader.TileMode.CLAMP));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);

            canvas.save();
            canvas.scale(scale, scale);

            float camX = x - vw * 0.34f;
            float camY = y - VIRTUAL_H * 0.58f;

            drawMountains(canvas, vw, camX, 0.16f, VIRTUAL_H * 0.52f,
                    Color.rgb(96, 140, 185), 90f, 0.0016f);
            drawMountains(canvas, vw, camX, 0.34f, VIRTUAL_H * 0.66f,
                    Color.rgb(126, 172, 212), 70f, 0.0026f);

            // 斜面
            path.reset();
            float step = 14f;
            path.moveTo(-step, VIRTUAL_H + 40f);
            for (float sx = -step; sx <= vw + step; sx += step) {
                float wx = camX + sx;
                path.lineTo(sx, groundY(wx) - camY);
            }
            path.lineTo(vw + step, VIRTUAL_H + 40f);
            path.close();
            paint.setShader(new LinearGradient(0, VIRTUAL_H * 0.3f, 0, VIRTUAL_H,
                    Color.WHITE, Color.rgb(196, 224, 244), Shader.TileMode.CLAMP));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawPath(path, paint);
            paint.setShader(null);

            // 雪面のライン
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(Color.rgb(150, 198, 232));
            path.reset();
            for (float sx = -step; sx <= vw + step; sx += step) {
                float wx = camX + sx;
                float sy = groundY(wx) - camY;
                if (sx == -step) path.moveTo(sx, sy); else path.lineTo(sx, sy);
            }
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);

            drawBackgroundTrees(canvas, vw, camX, camY);
            drawObstacles(canvas, vw, camX, camY);
            drawAvalanche(canvas, vw, camX, camY);
            drawParticles(canvas, camX, camY);
            drawSkier(canvas, camX, camY);
            drawSnowfall(canvas, vw);

            canvas.restore();
            drawHud(canvas, w, h, scale, vw);
        }

        private void drawMountains(Canvas canvas, float vw, float camX, float parallax,
                                   float baseY, int color, float amp, float freq) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.FILL);
            path.reset();
            path.moveTo(-20f, VIRTUAL_H);
            for (float sx = -20f; sx <= vw + 20f; sx += 26f) {
                float wx = camX * parallax + sx;
                float my = baseY
                        - Math.abs((float) Math.sin(wx * freq)) * amp
                        - Math.abs((float) Math.sin(wx * freq * 2.7f + 1.3f)) * amp * 0.45f;
                path.lineTo(sx, my);
            }
            path.lineTo(vw + 20f, VIRTUAL_H);
            path.close();
            canvas.drawPath(path, paint);
        }

        private void drawPine(Canvas canvas, float sx, float sy, float size, int color) {
            paint.setColor(Color.rgb(92, 64, 42));
            canvas.drawRect(sx - size * 0.05f, sy - size * 0.18f,
                    sx + size * 0.05f, sy, paint);
            paint.setColor(color);
            for (int i = 0; i < 3; i++) {
                float tierY = sy - size * (0.16f + i * 0.26f);
                float half = size * (0.34f - i * 0.075f);
                path.reset();
                path.moveTo(sx - half, tierY);
                path.lineTo(sx + half, tierY);
                path.lineTo(sx, tierY - size * 0.42f);
                path.close();
                canvas.drawPath(path, paint);
            }
            // 雪
            paint.setColor(Color.argb(210, 255, 255, 255));
            path.reset();
            path.moveTo(sx - size * 0.10f, sy - size * 0.86f);
            path.lineTo(sx + size * 0.10f, sy - size * 0.86f);
            path.lineTo(sx, sy - size * 1.08f);
            path.close();
            canvas.drawPath(path, paint);
        }

        private void drawBackgroundTrees(Canvas canvas, float vw, float camX, float camY) {
            int start = (int) Math.floor(camX / 210f) - 1;
            int end = (int) Math.floor((camX + vw) / 210f) + 1;
            for (int i = start; i <= end; i++) {
                int hsh = hash(i * 31 + 7);
                if (hsh % 100 < 38) continue;
                float wx = i * 210f + (hsh % 130);
                float wy = groundY(wx) - 26f - (hsh % 40);
                float size = 52f + (hsh % 46);
                drawPine(canvas, wx - camX, wy - camY, size,
                        Color.argb(165, 44, 92, 84));
            }
        }

        private void drawObstacles(Canvas canvas, float vw, float camX, float camY) {
            int start = (int) Math.floor(camX / 430f) - 1;
            int end = (int) Math.floor((camX + vw) / 430f) + 1;
            for (int i = start; i <= end; i++) {
                if (i < 0) continue;
                int type = obstacleType(i);
                if (type == OB_NONE) continue;
                float ox = obstacleX(i);
                float sx = ox - camX;
                float sy = groundY(ox) - camY;
                if (type == OB_TREE) {
                    drawPine(canvas, sx, sy + 4f, 118f, Color.rgb(24, 84, 62));
                } else if (type == OB_ROCK) {
                    paint.setColor(Color.rgb(105, 116, 128));
                    path.reset();
                    path.moveTo(sx - 34f, sy + 4f);
                    path.lineTo(sx - 18f, sy - 30f);
                    path.lineTo(sx + 8f, sy - 42f);
                    path.lineTo(sx + 34f, sy - 12f);
                    path.lineTo(sx + 36f, sy + 4f);
                    path.close();
                    canvas.drawPath(path, paint);
                    paint.setColor(Color.WHITE);
                    path.reset();
                    path.moveTo(sx - 18f, sy - 30f);
                    path.lineTo(sx + 8f, sy - 42f);
                    path.lineTo(sx + 18f, sy - 26f);
                    path.lineTo(sx - 4f, sy - 22f);
                    path.close();
                    canvas.drawPath(path, paint);
                } else if (type == OB_FLAG) {
                    if (i == lastFlagIndex) continue;
                    float bob = (float) Math.sin(elapsed * 4f + i) * 4f;
                    paint.setColor(Color.rgb(70, 70, 80));
                    paint.setStrokeWidth(4f);
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(sx, sy, sx, sy - 78f + bob, paint);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.rgb(255, 90, 60));
                    path.reset();
                    path.moveTo(sx, sy - 78f + bob);
                    path.lineTo(sx + 40f, sy - 66f + bob);
                    path.lineTo(sx, sy - 52f + bob);
                    path.close();
                    canvas.drawPath(path, paint);
                } else if (type == OB_POWDER) {
                    paint.setColor(Color.argb(190, 255, 255, 255));
                    canvas.drawOval(new RectF(sx - 78f, sy - 16f, sx + 78f, sy + 12f), paint);
                    paint.setColor(Color.argb(220, 170, 216, 248));
                    paint.setTextSize(24f);
                    paint.setTextAlign(Paint.Align.CENTER);
                    canvas.drawText("POWDER", sx, sy - 24f, paint);
                }
            }
        }

        private void drawAvalanche(Canvas canvas, float vw, float camX, float camY) {
            float frontX = avalancheX - camX;
            if (frontX < -260f) {
                // 画面外でも、近づいたら端に雪煙を見せる
                if (frontX < -420f) return;
            }
            // 雪崩本体（左側を埋める雪煙）
            for (int i = 0; i < 46; i++) {
                int hsh = hash(i * 17 + 3);
                float cx = frontX - (hsh % 300);
                float baseGround = groundY(camX + cx) - camY;
                float cy = baseGround - 30f - (hsh % 190)
                        + (float) Math.sin(elapsed * 6f + i * 1.7f) * 14f;
                float r = 46f + (hsh % 78);
                paint.setColor(Color.argb(225, 248, 252, 255));
                canvas.drawCircle(cx, cy, r, paint);
            }
            paint.setColor(Color.argb(235, 240, 248, 255));
            canvas.drawRect(-80f, 0f, Math.max(-80f, frontX - 190f), VIRTUAL_H, paint);
            // 前線の泡
            for (int i = 0; i < 16; i++) {
                int hsh = hash(i * 29 + 11);
                float cy = (hsh % (int) VIRTUAL_H)
                        + (float) Math.sin(elapsed * 8f + i) * 10f;
                float cx = frontX - 60f - (hsh % 130);
                paint.setColor(Color.argb(200, 255, 255, 255));
                canvas.drawCircle(cx, cy, 24f + (hsh % 40), paint);
            }
        }

        private void drawParticles(Canvas canvas, float camX, float camY) {
            for (Particle p : particles) {
                int alpha = (int) (255f * Math.max(0f, p.life / p.maxLife));
                paint.setColor(p.color);
                paint.setAlpha(alpha);
                canvas.drawCircle(p.x - camX, p.y - camY, p.size, paint);
            }
            paint.setAlpha(255);
        }

        private void drawSkier(Canvas canvas, float camX, float camY) {
            float sx = x - camX;
            float sy = y - camY;
            canvas.save();
            canvas.translate(sx, sy);
            canvas.rotate((float) Math.toDegrees(angle));

            float crouch = charging ? charge * 10f : 0f;
            boolean blink = invincibleTimer > 0f && crashTimer <= 0f
                    && ((int) (elapsed * 10f) % 2 == 0);
            if (blink) paint.setAlpha(110);

            // 板
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(Color.rgb(255, 90, 60));
            paint.setStrokeWidth(5f);
            canvas.drawLine(-30f, 0f, 34f, 0f, paint);
            canvas.drawLine(34f, 0f, 42f, -7f, paint);
            paint.setColor(Color.rgb(40, 90, 160));
            canvas.drawLine(-28f, 5f, 32f, 5f, paint);

            // 脚
            paint.setColor(Color.rgb(35, 45, 70));
            paint.setStrokeWidth(8f);
            canvas.drawLine(-4f, -2f, -12f, -22f + crouch * 0.5f, paint);
            canvas.drawLine(-12f, -22f + crouch * 0.5f, 2f, -36f + crouch, paint);
            canvas.drawLine(8f, -2f, 2f, -20f + crouch * 0.5f, paint);
            canvas.drawLine(2f, -20f + crouch * 0.5f, 6f, -36f + crouch, paint);

            // 胴体（ジャケット）
            paint.setColor(Color.rgb(255, 122, 45));
            paint.setStrokeWidth(13f);
            canvas.drawLine(3f, -36f + crouch, 16f, -62f + crouch, paint);

            // 腕とストック
            paint.setStrokeWidth(7f);
            canvas.drawLine(14f, -58f + crouch, 30f, -42f + crouch, paint);
            canvas.drawLine(14f, -58f + crouch, -2f, -44f + crouch, paint);
            paint.setColor(Color.rgb(60, 60, 70));
            paint.setStrokeWidth(3.5f);
            canvas.drawLine(30f, -42f + crouch, 16f, -4f, paint);
            canvas.drawLine(-2f, -44f + crouch, -20f, -6f, paint);

            // バックパック（ビーコン入り、という設定）
            paint.setColor(Color.rgb(30, 120, 110));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(new RectF(-8f, -66f + crouch, 8f, -40f + crouch),
                    6f, 6f, paint);

            // 頭・ヘルメット・ゴーグル
            paint.setColor(Color.rgb(255, 205, 160));
            canvas.drawCircle(22f, -74f + crouch, 11f, paint);
            paint.setColor(Color.rgb(255, 209, 102));
            path.reset();
            path.addArc(new RectF(10f, -88f + crouch, 34f, -64f + crouch), 180f, 180f);
            path.close();
            canvas.drawPath(path, paint);
            paint.setColor(Color.rgb(20, 40, 70));
            canvas.drawRoundRect(new RectF(20f, -78f + crouch, 34f, -70f + crouch),
                    3f, 3f, paint);

            paint.setAlpha(255);
            paint.setStyle(Paint.Style.FILL);
            canvas.restore();

            // ため具合ゲージ
            if (charging && charge > 0.02f) {
                paint.setColor(Color.argb(160, 0, 0, 0));
                canvas.drawRoundRect(new RectF(sx - 42f, sy - 118f, sx + 42f, sy - 104f),
                        7f, 7f, paint);
                paint.setColor(charge > 0.85f
                        ? Color.rgb(255, 90, 60) : Color.rgb(255, 209, 102));
                canvas.drawRoundRect(new RectF(sx - 39f, sy - 115f,
                        sx - 39f + 78f * charge, sy - 107f), 5f, 5f, paint);
            }
        }

        private void drawSnowfall(Canvas canvas, float vw) {
            paint.setColor(Color.argb(200, 255, 255, 255));
            for (int i = 0; i < snowX.length; i++) {
                canvas.drawCircle(snowX[i] * vw, snowY[i] * VIRTUAL_H,
                        1.6f * snowS[i], paint);
            }
        }

        private void drawHud(Canvas canvas, int w, int h, float scale, float vw) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.LEFT);

            if (state == STATE_TITLE) {
                paint.setColor(Color.argb(120, 8, 30, 55));
                canvas.drawRect(0, 0, w, h, paint);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setColor(Color.WHITE);
                paint.setFakeBoldText(true);
                paint.setTextSize(64f * scale);
                canvas.drawText("バックカントリー", w / 2f, h * 0.30f, paint);
                paint.setFakeBoldText(false);
                paint.setTextSize(25f * scale);
                canvas.drawText("雪崩から逃げながら、誰も滑っていない斜面を滑り降りろ",
                        w / 2f, h * 0.30f + 52f * scale, paint);
                paint.setTextSize(23f * scale);
                float ly = h * 0.52f;
                canvas.drawText("右側を長押し … しゃがんでためる（離すとジャンプ）",
                        w / 2f, ly, paint);
                canvas.drawText("空中で長押し … バックフリップ", w / 2f, ly + 38f * scale, paint);
                canvas.drawText("左側を長押し … ブレーキ", w / 2f, ly + 76f * scale, paint);
                canvas.drawText("木と岩を避けて、旗とパウダーを狙え", w / 2f, ly + 114f * scale, paint);
                if (bestDistance > 0) {
                    paint.setColor(Color.rgb(255, 209, 102));
                    canvas.drawText("ベスト: " + bestDistance + "m / " + bestScore + "点",
                            w / 2f, ly + 162f * scale, paint);
                    paint.setColor(Color.WHITE);
                }
                float pulse = 0.65f + 0.35f * (float) Math.sin(elapsed * 4f);
                paint.setAlpha((int) (255f * pulse));
                paint.setTextSize(30f * scale);
                paint.setFakeBoldText(true);
                canvas.drawText("タップでドロップイン", w / 2f, h * 0.90f, paint);
                paint.setAlpha(255);
                paint.setFakeBoldText(false);
                paint.setTextSize(17f * scale);
                paint.setColor(Color.argb(200, 255, 255, 255));
                canvas.drawText("0.1-test1（テスト版）・権限なし", w / 2f, h * 0.955f, paint);
                return;
            }

            // スコア表示
            paint.setColor(Color.argb(130, 8, 30, 55));
            canvas.drawRoundRect(new RectF(14f * scale, 12f * scale,
                    330f * scale, 104f * scale), 16f * scale, 16f * scale, paint);
            paint.setColor(Color.WHITE);
            paint.setFakeBoldText(true);
            paint.setTextSize(30f * scale);
            canvas.drawText(distanceMeters() + " m", 30f * scale, 52f * scale, paint);
            paint.setTextSize(22f * scale);
            int kmh = (int) ((grounded ? speed : Math.abs(vx)) * 0.16f);
            canvas.drawText(score + "点  " + kmh + "km/h  旗" + flags,
                    30f * scale, 88f * scale, paint);
            paint.setFakeBoldText(false);

            // 雪崩との距離バー
            float gap = clamp((x - avalancheX) / 1150f, 0f, 1f);
            float barW = 260f * scale;
            float barX = w - barW - 18f * scale;
            paint.setColor(Color.argb(130, 8, 30, 55));
            canvas.drawRoundRect(new RectF(barX - 10f * scale, 12f * scale,
                    w - 8f * scale, 66f * scale), 14f * scale, 14f * scale, paint);
            paint.setColor(Color.WHITE);
            paint.setTextSize(17f * scale);
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("雪崩", w - 22f * scale, 36f * scale, paint);
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setColor(Color.argb(160, 255, 255, 255));
            canvas.drawRoundRect(new RectF(barX, 44f * scale, barX + barW, 56f * scale),
                    6f * scale, 6f * scale, paint);
            paint.setColor(gap < 0.32f ? Color.rgb(255, 70, 50)
                    : gap < 0.55f ? Color.rgb(255, 170, 60) : Color.rgb(90, 210, 140));
            canvas.drawRoundRect(new RectF(barX, 44f * scale,
                    barX + barW * gap, 56f * scale), 6f * scale, 6f * scale, paint);

            if (messageTimer > 0f && state == STATE_PLAYING) {
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setFakeBoldText(true);
                paint.setTextSize(34f * scale);
                paint.setColor(Color.argb(150, 8, 30, 55));
                canvas.drawText(message, w / 2f + 2f * scale, h * 0.20f + 2f * scale, paint);
                paint.setColor(Color.rgb(255, 224, 130));
                canvas.drawText(message, w / 2f, h * 0.20f, paint);
                paint.setFakeBoldText(false);
            }

            if (state == STATE_GAMEOVER) {
                paint.setColor(Color.argb(150, 8, 30, 55));
                canvas.drawRect(0, 0, w, h, paint);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setColor(Color.WHITE);
                paint.setFakeBoldText(true);
                paint.setTextSize(54f * scale);
                canvas.drawText("雪崩に捕まった！", w / 2f, h * 0.32f, paint);
                paint.setFakeBoldText(false);
                paint.setTextSize(30f * scale);
                canvas.drawText(distanceMeters() + "m 滑走 / " + score + "点 / 旗 " + flags + "本",
                        w / 2f, h * 0.32f + 58f * scale, paint);
                paint.setColor(Color.rgb(255, 209, 102));
                paint.setTextSize(25f * scale);
                canvas.drawText("ベスト: " + bestDistance + "m / " + bestScore + "点",
                        w / 2f, h * 0.32f + 102f * scale, paint);
                paint.setColor(Color.WHITE);
                if (stateTimer > 0.7f) {
                    float pulse = 0.65f + 0.35f * (float) Math.sin(elapsed * 4f);
                    paint.setAlpha((int) (255f * pulse));
                    paint.setFakeBoldText(true);
                    paint.setTextSize(29f * scale);
                    canvas.drawText("タップでもう一本", w / 2f, h * 0.78f, paint);
                    paint.setAlpha(255);
                    paint.setFakeBoldText(false);
                }
            }
        }

        // ---------------- スレッド ----------------

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            resume();
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            pause();
        }

        void resume() {
            if (running) return;
            running = true;
            thread = new Thread(this, "bc-game");
            thread.start();
        }

        void pause() {
            running = false;
            Thread t = thread;
            thread = null;
            if (t != null) {
                try {
                    t.join(600);
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void run() {
            long last = System.nanoTime();
            while (running) {
                long now = System.nanoTime();
                float dt = (now - last) / 1_000_000_000f;
                last = now;
                if (dt > 0.05f) dt = 0.05f;
                if (dt < 0f) dt = 0f;
                try {
                    update(dt);
                } catch (Throwable ignored) {
                }
                Canvas canvas = null;
                try {
                    canvas = getHolder().lockCanvas();
                    if (canvas != null) {
                        try {
                            drawFrame(canvas);
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (canvas != null) {
                        try {
                            getHolder().unlockCanvasAndPost(canvas);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                try {
                    Thread.sleep(8);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
