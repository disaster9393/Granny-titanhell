package com.titanhell.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable {

    // ================= НАСТРОЙКИ (меняй здесь) =================
    static final float BASE_SPEED = 1.0f;      // базовая скорость врага, клеток/сек
    static final float SPEED_MULT = 5000f;     // множитель скорости (x5000)
    static final float FOG_DIST = 3.2f;        // насколько далеко видно сквозь чёрный туман
    static final float NIGHT_SECONDS = 240f;   // длина единственной ночи
    static final int KEYS_NEEDED = 3;          // сколько ключей нужно для выхода
    static final float ITEM_HOP = 1.0f;        // предметы меняют место раз в секунду
    static final float PLAYER_SPEED = 2.0f;
    static final int COLS = 240;               // разрешение лучей
    // ===========================================================

    static final int MW = 24, MH = 20;
    static final String[] TEMPLATE = {
            "########################",
            "#....#.......#.........#",
            "#....B.......p.........#",
            "#....#.......#.........#",
            "#....#.......#.........#",
            "####p#####p#####p#######",
            "#......#.........#.....#",
            "#......#.........#.....#",
            "#......p.........p.....#",
            "#......#.........#.....#",
            "####p########p##p###p###",
            "#.........#.......#....#",
            "#.........#.......p....#",
            "#.........p.......#....#",
            "#.........#.......#....#",
            "####p###########p#######",
            "#...........#..........#",
            "#...........p.........E#",
            "#...........#..........#",
            "########################"
    };
    static final int START_X = 2, START_Y = 2;
    static final int EXIT_X = 22, EXIT_Y = 17;

    static final int PLAY = 0, DEAD = 1, WIN = 2, TIME = 3;

    final char[][] m = new char[MH][MW];
    final Random rnd = new Random();
    final Object lock = new Object();

    SurfaceHolder holder;
    Thread thread;
    volatile boolean running = false;
    volatile boolean restart = false;

    // игрок
    float px, py, ang;
    float dirX, dirY, planeX, planeY;
    float walked;

    // состояние
    int state = PLAY;
    float stateTime;
    float timeLeft;
    int keysGot;
    float hintTimer;
    float timeAcc;

    // предметы
    final float[] ix = new float[KEYS_NEEDED];
    final float[] iy = new float[KEYS_NEEDED];
    final boolean[] igot = new boolean[KEYS_NEEDED];
    float itemTimer;
    final ArrayList<int[]> reach = new ArrayList<>();

    // враг
    float ex, ey;
    boolean enemyOn;

    // управление
    int joyId = -1, lookId = -1;
    float jbx, jby, jx, jy, lastLX, lookDX;

    // графика
    int W, H;
    float[] zbuf = new float[COLS];
    Paint p = new Paint();
    Paint tp = new Paint();
    Shader floorShader, ceilShader, vignetteShader;

    // звук
    AudioTrack track;
    short[] creak;
    final ExecutorService audioExec = Executors.newSingleThreadExecutor();
    final AtomicInteger pending = new AtomicInteger(0);

    public GameView(Context ctx) {
        super(ctx);
        holder = getHolder();
        holder.addCallback(this);
        tp.setAntiAlias(true);
        tp.setColor(Color.rgb(255, 50, 50));
        tp.setFakeBoldText(true);
        initAudio();
        newGame();
    }

    // ---------------------------------------------------------- звук
    void initAudio() {
        try {
            int sr = 22050;
            int n = (int) (sr * 0.25f);
            creak = new short[n];
            Random r = new Random(7);
            double ph = 0;
            for (int i = 0; i < n; i++) {
                double t = i / (double) n;
                double f = 90 + 70 * t + 35 * Math.sin(t * 38);
                ph += 2 * Math.PI * f / sr;
                double saw = ((ph / (2 * Math.PI)) % 1.0) * 2 - 1;
                double noise = (r.nextDouble() * 2 - 1);
                double trem = 0.55 + 0.45 * Math.sin(t * 150);
                double env = Math.sin(Math.PI * t);
                double s = (saw * 0.55 + noise * 0.45) * trem * env * 0.8;
                creak[i] = (short) (s * 30000);
            }
            int buf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(buf, n * 4), AudioTrack.MODE_STREAM);
            track.play();
        } catch (Throwable t) {
            track = null;
        }
    }

    void playCreak() {
        if (track == null || pending.get() >= 2) return;
        pending.incrementAndGet();
        audioExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    track.write(creak, 0, creak.length);
                } catch (Throwable ignored) {
                }
                pending.decrementAndGet();
            }
        });
    }

    public void release() {
        running = false;
        audioExec.shutdownNow();
        try {
            if (track != null) {
                track.stop();
                track.release();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------- новая игра
    void newGame() {
        synchronized (lock) {
            for (int y = 0; y < MH; y++) m[y] = TEMPLATE[y].toCharArray();

            // закрываем половину проходов, но так, чтобы выход оставался достижим
            ArrayList<int[]> ps = new ArrayList<>();
            for (int y = 0; y < MH; y++)
                for (int x = 0; x < MW; x++)
                    if (m[y][x] == 'p') {
                        ps.add(new int[]{x, y});
                        m[y][x] = '.';
                    }
            Collections.shuffle(ps, rnd);
            int toClose = ps.size() / 2, closed = 0;
            for (int[] c : ps) {
                if (closed >= toClose) break;
                m[c[1]][c[0]] = '#';
                if (bfs(START_X, START_Y, true)[EXIT_Y][EXIT_X] >= 0) closed++;
                else m[c[1]][c[0]] = '.';
            }

            // достижимые клетки
            int[][] d = bfs(START_X, START_Y, true);
            reach.clear();
            ArrayList<int[]> far = new ArrayList<>();
            for (int y = 0; y < MH; y++)
                for (int x = 0; x < MW; x++)
                    if (d[y][x] >= 0 && m[y][x] == '.') {
                        reach.add(new int[]{x, y});
                        if (d[y][x] > 10) far.add(new int[]{x, y});
                    }

            px = START_X + 0.5f;
            py = START_Y + 0.5f;
            ang = 0f;
            dirX = 1f;
            dirY = 0f;
            planeX = 0f;
            planeY = 0.66f;
            walked = 0;
            state = PLAY;
            stateTime = 0;
            timeLeft = NIGHT_SECONDS;
            keysGot = 0;
            hintTimer = 0;
            itemTimer = 0;
            Arrays.fill(igot, false);
            relocateItems();

            int[] s = far.get(rnd.nextInt(far.size()));
            ex = s[0] + 0.5f;
            ey = s[1] + 0.5f;
            enemyOn = false;
            joyId = -1;
            lookId = -1;
            jx = jy = 0;
            lookDX = 0;
            restart = false;
        }
    }

    void relocateItems() {
        for (int i = 0; i < KEYS_NEEDED; i++) {
            if (igot[i]) continue;
            int[] c = reach.get(rnd.nextInt(reach.size()));
            ix[i] = c[0] + 0.5f;
            iy[i] = c[1] + 0.5f;
        }
    }

    int[][] bfs(int sx, int sy, boolean passDoors) {
        int[][] d = new int[MH][MW];
        for (int[] r : d) Arrays.fill(r, -1);
        ArrayDeque<int[]> q = new ArrayDeque<>();
        d[sy][sx] = 0;
        q.add(new int[]{sx, sy});
        final int[] DX = {1, -1, 0, 0};
        final int[] DY = {0, 0, 1, -1};
        while (!q.isEmpty()) {
            int[] c = q.poll();
            for (int k = 0; k < 4; k++) {
                int nx = c[0] + DX[k], ny = c[1] + DY[k];
                if (nx < 0 || ny < 0 || nx >= MW || ny >= MH || d[ny][nx] >= 0) continue;
                char ch = m[ny][nx];
                boolean ok = ch == '.' || (passDoors && (ch == 'B' || ch == 'E'));
                if (!ok) continue;
                d[ny][nx] = d[c[1]][c[0]] + 1;
                q.add(new int[]{nx, ny});
            }
        }
        return d;
    }

    // ---------------------------------------------------------- логика
    boolean solid(float x, float y) {
        int cx = (int) Math.floor(x), cy = (int) Math.floor(y);
        if (cx < 0 || cy < 0 || cx >= MW || cy >= MH) return true;
        char c = m[cy][cx];
        if (c == 'B') {          // игрок открыл дверь своей спальни
            m[cy][cx] = '.';
            enemyOn = true;      // ...и враг начинает движение
            return false;
        }
        return c == '#' || c == 'E';
    }

    boolean free(float x, float y) {
        float r = 0.22f;
        return !solid(x - r, y - r) && !solid(x + r, y - r)
                && !solid(x - r, y + r) && !solid(x + r, y + r);
    }

    void update(float dt) {
        synchronized (lock) {
            if (restart) {
                newGame();
                return;
            }
            if (state != PLAY) {
                stateTime += dt;
                return;
            }
            timeLeft -= dt;
            if (timeLeft <= 0) {
                state = TIME;
                stateTime = 0;
                return;
            }
            timeAcc += dt;

            // поворот и направление
            ang += lookDX * 0.0055f;
            lookDX = 0;
            dirX = (float) Math.cos(ang);
            dirY = (float) Math.sin(ang);
            planeX = -dirY * 0.66f;
            planeY = dirX * 0.66f;

            // движение
            float f = -jy, s = jx;
            float vx = (dirX * f - dirY * s) * PLAYER_SPEED;
            float vy = (dirY * f + dirX * s) * PLAYER_SPEED;
            float ox = px, oy = py;
            if (free(px + vx * dt, py)) px += vx * dt;
            if (free(px, py + vy * dt)) py += vy * dt;
            float moved = (float) Math.hypot(px - ox, py - oy);
            walked += moved;
            if (walked > 0.5f) {          // пол скрипит ВЕЗДЕ и при каждом шаге
                walked = 0;
                playCreak();
            }

            // предметы прыгают раз в секунду
            itemTimer += dt;
            if (itemTimer >= ITEM_HOP) {
                itemTimer = 0;
                relocateItems();
            }
            for (int i = 0; i < KEYS_NEEDED; i++) {
                if (!igot[i] && Math.hypot(ix[i] - px, iy[i] - py) < 0.6f) {
                    igot[i] = true;
                    keysGot++;
                }
            }

            // выход
            float de = (float) Math.hypot(EXIT_X + 0.5f - px, EXIT_Y + 0.5f - py);
            if (de < 1.4f) {
                if (keysGot >= KEYS_NEEDED) {
                    state = WIN;
                    stateTime = 0;
                    return;
                }
                hintTimer = 1.5f;
            }
            if (hintTimer > 0) hintTimer -= dt;

            // враг
            if (enemyOn) {
                moveEnemy(dt);
                if (Math.hypot(ex - px, ey - py) < 0.7f) {
                    state = DEAD;
                    stateTime = 0;
                }
            }
        }
    }

    void moveEnemy(float dt) {
        int[][] d = bfs((int) px, (int) py, false);
        float step = BASE_SPEED * SPEED_MULT * dt;
        for (int it = 0; it < 400 && step > 0; it++) {
            int cx = (int) ex, cy = (int) ey;
            float tx, ty;
            if (cx == (int) px && cy == (int) py) {
                tx = px;
                ty = py;
            } else {
                int cd = d[cy][cx];
                if (cd < 0) break;
                int bx = cx, by = cy;
                final int[] DX = {1, -1, 0, 0};
                final int[] DY = {0, 0, 1, -1};
                for (int k = 0; k < 4; k++) {
                    int nx = cx + DX[k], ny = cy + DY[k];
                    if (nx < 0 || ny < 0 || nx >= MW || ny >= MH) continue;
                    if (d[ny][nx] >= 0 && d[ny][nx] < cd) {
                        bx = nx;
                        by = ny;
                        break;
                    }
                }
                tx = bx + 0.5f;
                ty = by + 0.5f;
            }
            float dx = tx - ex, dy = ty - ey;
            float dist = (float) Math.sqrt(dx * dx + dy * dy);
            if (dist <= step) {
                ex = tx;
                ey = ty;
                step -= dist;
                if (cx == (int) px && cy == (int) py) break;
            } else {
                ex += dx / dist * step;
                ey += dy / dist * step;
                step = 0;
            }
        }
    }

    // ---------------------------------------------------------- рисование
    void buildShaders() {
        floorShader = new LinearGradient(0, H / 2f, 0, H, 0xFF000000, 0xFF3C0000, Shader.TileMode.CLAMP);
        ceilShader = new LinearGradient(0, H / 2f, 0, 0, 0xFF000000, 0xFF1C0000, Shader.TileMode.CLAMP);
        vignetteShader = new RadialGradient(W / 2f, H / 2f, W * 0.62f,
                0x00000000, 0xF0000000, Shader.TileMode.CLAMP);
        tp.setTextSize(H * 0.06f);
    }

    int shade(int r, int g, int b, float k) {
        return Color.rgb((int) (r * k), (int) (g * k), (int) (b * k));
    }

    void render(Canvas c) {
        if (c.getWidth() != W || c.getHeight() != H) {
            W = c.getWidth();
            H = c.getHeight();
            buildShaders();
        }
        synchronized (lock) {
            c.drawColor(Color.BLACK);
            p.setStyle(Paint.Style.FILL);
            p.setShader(ceilShader);
            c.drawRect(0, 0, W, H / 2f, p);
            p.setShader(floorShader);
            c.drawRect(0, H / 2f, W, H, p);
            p.setShader(null);

            float flick = 0.88f + 0.12f * rnd.nextFloat();
            float colW = (float) W / COLS;

            for (int i = 0; i < COLS; i++) {
                float cam = 2f * i / COLS - 1f;
                float rdx = dirX + planeX * cam, rdy = dirY + planeY * cam;
                int mx = (int) px, my = (int) py;
                float ddx = rdx == 0 ? 1e30f : Math.abs(1f / rdx);
                float ddy = rdy == 0 ? 1e30f : Math.abs(1f / rdy);
                int stepX, stepY;
                float sdx, sdy;
                if (rdx < 0) {
                    stepX = -1;
                    sdx = (px - mx) * ddx;
                } else {
                    stepX = 1;
                    sdx = (mx + 1f - px) * ddx;
                }
                if (rdy < 0) {
                    stepY = -1;
                    sdy = (py - my) * ddy;
                } else {
                    stepY = 1;
                    sdy = (my + 1f - py) * ddy;
                }
                int side = 0;
                char hit = '#';
                for (int k = 0; k < 40; k++) {
                    if (sdx < sdy) {
                        sdx += ddx;
                        mx += stepX;
                        side = 0;
                    } else {
                        sdy += ddy;
                        my += stepY;
                        side = 1;
                    }
                    if (mx < 0 || my < 0 || mx >= MW || my >= MH) {
                        hit = '#';
                        break;
                    }
                    char ch = m[my][mx];
                    if (ch == '#' || ch == 'B' || ch == 'E') {
                        hit = ch;
                        break;
                    }
                }
                float dist = side == 0 ? sdx - ddx : sdy - ddy;
                if (dist < 0.05f) dist = 0.05f;
                zbuf[i] = dist;

                float lh = H / dist;
                float top = H / 2f - lh / 2f, bot = H / 2f + lh / 2f;
                float fog = 1f - dist / FOG_DIST;
                if (fog <= 0.01f) continue;
                fog = fog * fog * flick;

                int r, g, b;
                if (hit == 'B') {
                    r = 140; g = 45; b = 10;
                } else if (hit == 'E') {
                    r = 255; g = 70; b = 70;
                } else {
                    r = side == 0 ? 150 : 100;
                    g = side == 0 ? 12 : 8;
                    b = g;
                }
                p.setColor(shade(r, g, b, fog));
                c.drawRect(i * colW, top, (i + 1) * colW + 1, bot, p);
            }

            // спрайты: сортировка от дальних к ближним
            ArrayList<float[]> sp = new ArrayList<>();
            for (int i = 0; i < KEYS_NEEDED; i++)
                if (!igot[i]) sp.add(new float[]{ix[i], iy[i], 0, dist2(ix[i], iy[i])});
            if (enemyOn) sp.add(new float[]{ex, ey, 1, dist2(ex, ey)});
            Collections.sort(sp, new java.util.Comparator<float[]>() {
                @Override
                public int compare(float[] a, float[] b) {
                    return Float.compare(b[3], a[3]);
                }
            });
            for (float[] s : sp) drawSprite(c, s[0], s[1], (int) s[2], colW, flick);

            // чёрный туман по краям
            p.setShader(vignetteShader);
            c.drawRect(0, 0, W, H, p);
            p.setShader(null);

            drawHud(c);
        }
    }

    float dist2(float x, float y) {
        return (x - px) * (x - px) + (y - py) * (y - py);
    }

    void drawSprite(Canvas c, float sx, float sy, int type, float colW, float flick) {
        float dx = sx - px, dy = sy - py;
        float inv = 1f / (planeX * dirY - dirX * planeY);
        float tx = inv * (dirY * dx - dirX * dy);
        float ty = inv * (-planeY * dx + planeX * dy);
        if (ty < 0.15f) return;
        float fog = 1f - ty / FOG_DIST;
        if (fog <= 0.02f) return;
        fog = fog * fog * flick;

        float scrX = (W / 2f) * (1f + tx / ty);
        float sh = H / ty;
        float sw = type == 1 ? sh * 0.45f : sh * 0.2f;
        float floorY = H / 2f + sh / 2f;
        float left = scrX - sw / 2f;
        int c0 = Math.max(0, (int) (left / colW));
        int c1 = Math.min(COLS - 1, (int) ((left + sw) / colW));

        for (int col = c0; col <= c1; col++) {
            if (zbuf[col] < ty) continue;
            float u = ((col + 0.5f) * colW - left) / sw;
            float x0 = col * colW, x1 = (col + 1) * colW + 1;
            if (type == 0) {
                // ключ: яркий красный ромб у пола
                float h = sh * 0.2f;
                float mid = floorY - sh * 0.28f;
                float half = h * (0.5f - Math.abs(u - 0.5f));
                p.setColor(shade(255, 90, 70, fog));
                c.drawRect(x0, mid - half, x1, mid + half, p);
            } else {
                // враг: высокая сгорбленная тёмная фигура со светящимися глазами
                float top = floorY - sh * 0.95f;
                                if (u > 0.08f && u < 0.92f) {
                    p.setColor(shade(70, 0, 0, fog));
                    c.drawRect(x0, top + sh * 0.26f, x1, floorY, p);
                }
                if (u > 0.28f && u < 0.72f) {
                    p.setColor(shade(55, 0, 0, fog));
                    c.drawRect(x0, top, x1, top + sh * 0.3f, p);
                    if ((u > 0.34f && u < 0.44f) || (u > 0.56f && u < 0.66f)) {
                        p.setColor(shade(255, 220, 200, Math.min(1f, fog * 2f)));
                        c.drawRect(x0, top + sh * 0.1f, x1, top + sh * 0.14f, p);
                    }
                }
            }
        }
    }

    void drawHud(Canvas c) {
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setTextSize(H * 0.06f);
        c.drawText("Ключи: " + keysGot + "/" + KEYS_NEEDED, W * 0.03f, H * 0.08f, tp);
        tp.setTextAlign(Paint.Align.RIGHT);
        int s = Math.max(0, (int) timeLeft);
        c.drawText("До рассвета " + (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60),
                W * 0.97f, H * 0.08f, tp);

        tp.setTextAlign(Paint.Align.CENTER);
        if (hintTimer > 0 && state == PLAY)
            c.drawText("Нужно " + KEYS_NEEDED + " ключа", W / 2f, H * 0.2f, tp);
        if (!enemyOn && state == PLAY && timeLeft > NIGHT_SECONDS - 6)
            c.drawText("Открой дверь спальни...", W / 2f, H * 0.92f, tp);

        // джойстик
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setColor(Color.argb(120, 255, 40, 40));
        float cx = joyId >= 0 ? jbx : W * 0.15f;
        float cy = joyId >= 0 ? jby : H * 0.75f;
        float R = H * 0.16f;
        c.drawCircle(cx, cy, R, p);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(cx + jx * R, cy + jy * R, R * 0.35f, p);

        if (state != PLAY) {
            p.setColor(Color.argb(170, 0, 0, 0));
            c.drawRect(0, 0, W, H, p);
            tp.setTextSize(H * 0.14f);
            String t = state == DEAD ? "ТЫ УМЕР" : state == WIN ? "ТЫ СБЕЖАЛ" : "НОЧЬ ОКОНЧЕНА";
            c.drawText(t, W / 2f, H * 0.5f, tp);
            tp.setTextSize(H * 0.06f);
            c.drawText("Тап — начать заново", W / 2f, H * 0.65f, tp);
        }
    }

    // ---------------------------------------------------------- ввод
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        int idx = e.getActionIndex();
        int id = e.getPointerId(idx);
        synchronized (lock) {
            switch (a) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (state != PLAY) {
                        if (stateTime > 1.2f) restart = true;
                        return true;
                    }
                    float x = e.getX(idx), y = e.getY(idx);
                    if (x < getWidth() / 2f && joyId < 0) {
                        joyId = id;
                        jbx = x;
                        jby = y;
                        jx = jy = 0;
                    } else if (x >= getWidth() / 2f && lookId < 0) {
                        lookId = id;
                        lastLX = x;
                    }
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    float R = getHeight() * 0.16f;
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        int pid = e.getPointerId(i);
                        float x = e.getX(i), y = e.getY(i);
                        if (pid == joyId) {
                            float dx = (x - jbx) / R, dy = (y - jby) / R;
                            float l = (float) Math.sqrt(dx * dx + dy * dy);
                            if (l > 1f) {
                                dx /= l;
                                dy /= l;
                            }
                            jx = dx;
                            jy = dy;
                        } else if (pid == lookId) {
                            lookDX += x - lastLX;
                            lastLX = x;
                        }
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (a == MotionEvent.ACTION_CANCEL) {
                        joyId = -1;
                        lookId = -1;
                        jx = jy = 0;
                    }
                    if (id == joyId) {
                        joyId = -1;
                        jx = jy = 0;
                    }
                    if (id == lookId) lookId = -1;
                    break;
                }
            }
        }
        return true;
    }

    // ---------------------------------------------------------- поток
    @Override
    public void surfaceCreated(SurfaceHolder h) {
        running = true;
        thread = new Thread(this);
        thread.start();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        running = false;
        try {
            if (thread != null) thread.join();
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void run() {
        long last = System.nanoTime();
        while (running) {
            long now = System.nanoTime();
            float dt = Math.min(0.05f, (now - last) / 1e9f);
            last = now;
            update(dt);
            Canvas c = null;
            try {
                c = holder.lockCanvas();
                if (c != null) render(c);
            } finally {
                if (c != null) holder.unlockCanvasAndPost(c);
            }
        }
    }
}
