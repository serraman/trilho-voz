package pt.jorge.trilho.core;

import java.util.Locale;

/** Recebe posições do GPS e decide o que dizer. */
public final class Navigator {

    public interface Speaker { void say(String text); }

    public enum State { WAITING, APPROACH, ON, OFF, FINISHED }

    private final Route route;
    private final Track t;
    private final Speaker sp;

    private State state = State.WAITING;
    private double progress = -1, maxProgress = -1, lastOnProgress = 0;
    private double lat = Double.NaN, lon = Double.NaN, heading = Double.NaN;
    private double prevLat = Double.NaN, prevLon = Double.NaN;
    private long offSince = 0, lastOffMsg = 0, lastApproachMsg = 0, lastWrongMsg = 0;
    private double lastOffDist = -1;
    private boolean wrongWay = false;
    private boolean startedOnce = false;
    private double lastReminder = 0;
    private double crossDist = 0;
    private double speed = 1.3, speedProg = -1;   // velocidade estimada (m/s), para antecipar os avisos
    private long speedTime = 0;
    private String nextLine = "À espera do GPS…";

    public Navigator(Route route, Speaker sp) {
        this.route = route;
        this.t = route.track;
        this.sp = sp;
    }

    public State state() { return state; }
    public double progress() { return Math.max(0, progress); }
    public double total() { return route.length(); }
    public double crossDist() { return crossDist; }
    public String nextLine() { return nextLine; }
    public double lat() { return lat; }
    public double lon() { return lon; }
    public boolean wrongWay() { return wrongWay; }

    /**
     * Nova posição. heading = rumo do movimento (NaN se desconhecido), acc = precisão (m).
     */
    public void onFix(double la, double lo, double acc, double hd, long now) {
        // rumo do movimento: do GPS ou das últimas posições
        if (!Double.isNaN(hd)) heading = hd;
        else if (!Double.isNaN(prevLat) && Geo.dist(prevLat, prevLon, la, lo) >= 8) {
            heading = Geo.bearing(prevLat, prevLon, la, lo);
        }
        if (Double.isNaN(prevLat) || Geo.dist(prevLat, prevLon, la, lo) >= 8) { prevLat = la; prevLon = lo; }
        lat = la; lon = lo;
        if (state == State.FINISHED) return;
        if (acc > 60) { nextLine = "Sinal de GPS fraco…"; return; }

        double onThr = 25 + Math.min(acc, 30) * 0.5;
        double offThr = onThr + 10;

        Track.Proj glob = t.project(la, lo);
        Track.Proj p = null;
        if (state == State.ON) {
            // várias passagens possíveis (ida e volta): escolher a que bate com o sentido do movimento
            double bestScore = Double.MAX_VALUE;
            for (Track.Proj c : t.candidates(la, lo, progress - 60, progress + 150, offThr)) {
                double score = c.cross + Math.abs(c.along - progress) * 0.05;
                if (!Double.isNaN(heading)) {
                    double tb = t.bearingBetween(c.along - 10, c.along + 10);
                    if (Math.abs(Geo.angleDiff(heading, tb)) > 100) score += 15;
                }
                if (score < bestScore) { bestScore = score; p = c; }
            }
            if (p == null) p = t.projectFirst(la, lo, onThr, progress - 150);
        } else if (state == State.OFF) {
            Track.Proj loc = t.project(la, lo, lastOnProgress - 300, lastOnProgress + 600);
            if (loc != null && loc.cross <= onThr) p = loc;
            else p = t.projectFirst(la, lo, onThr, lastOnProgress - 300);
        } else {
            p = t.projectFirst(la, lo, onThr, 0);
        }
        if (p == null) p = glob;
        crossDist = Math.min(p.cross, glob.cross);

        switch (state) {
            case WAITING:
            case APPROACH:
                if (p.cross <= onThr) {
                    if (state == State.APPROACH) say("Chegou ao percurso.");
                    joinTrack(p.along);
                    if (!startedOnce) {
                        startedOnce = true;
                        if (p.along > 100) say("Entrou no percurso a " + fmt(p.along) + " do início.");
                        straightMessage(true);
                    }
                } else {
                    if (state == State.WAITING || now - lastApproachMsg > 60000) {
                        state = State.APPROACH;
                        lastApproachMsg = now;
                        Track.Proj st = t.project(la, lo, -1, 30);
                        String txt;
                        if (st != null && Geo.dist(la, lo, st.lat, st.lon) < glob.cross + 200) {
                            txt = "O início do percurso está a " + fmt(Geo.dist(la, lo, st.lat, st.lon))
                                    + ", " + dirTo(st.lat, st.lon) + ".";
                        } else {
                            txt = "O percurso está a " + fmt(glob.cross) + ", " + dirTo(glob.lat, glob.lon) + ".";
                        }
                        say(txt);
                    }
                    nextLine = "Percurso a " + fmtShort(glob.cross);
                }
                return;

            case OFF:
                if (p.cross <= onThr) {
                    say("Voltou ao percurso.");
                    joinTrack(p.along);
                    straightMessage(false);
                } else if (now - lastOffMsg > 40000) {
                    offMessage(now, glob, true);
                } else {
                    updateOffLine(glob);
                }
                return;

            case ON:
                if (p.cross > offThr) {
                    if (offSince == 0) offSince = now;
                    if (now - offSince >= 8000) {
                        state = State.OFF;
                        offMessage(now, glob, false);
                        return;
                    }
                } else {
                    offSince = 0;
                    progress = p.along;
                    lastOnProgress = progress;
                }
                onTrack(now);
                return;

            default:
        }
    }

    private void joinTrack(double along) {
        state = State.ON;
        progress = along;
        maxProgress = along;
        lastOnProgress = along;
        offSince = 0;
        wrongWay = false;
        lastReminder = along;
        lastOffDist = -1;
        speedProg = -1;
        // avisos de viragens já passadas não se fazem
        for (Route.Event e : route.events) {
            if (e.d < along - 5) { e.far = e.near = e.now = e.straight = true; }
            else if (e.now && e.d < along + 20) { e.straight = true; }
            else if (e.d - along < 60) { e.far = true; }
        }
        for (Route.Climb c : route.climbs) if (c.end < along + 20) c.said = true;
    }

    // ------------------------------------------------------------ no percurso

    private void onTrack(long now) {
        double total = route.length();
        if (speedProg >= 0 && now - speedTime >= 3000) {
            double v = (progress - speedProg) / ((now - speedTime) / 1000.0);
            if (v >= 0 && v < 20) speed = speed * 0.6 + v * 0.4;
            speedProg = progress; speedTime = now;
        } else if (speedProg < 0) { speedProg = progress; speedTime = now; }
        // a pé os avisos são a 250 / 50 m e "agora" a ~18 m; de bicicleta vêm mais cedo
        double dNow = Math.max(18, speed * 4);
        double dNear = Math.max(60, speed * 12);
        double dFar = Math.max(250, speed * 35);
        if (progress >= total - 20) {
            state = State.FINISHED;
            say("Chegou ao fim do percurso. Parabéns!");
            nextLine = "Fim do percurso";
            return;
        }

        // sentido contrário
        if (progress > maxProgress) maxProgress = progress;
        if (!wrongWay && maxProgress - progress > 40) {
            wrongWay = true;
            lastWrongMsg = now;
            say("Atenção, está a andar no sentido contrário do percurso. Dê meia volta.");
        } else if (wrongWay) {
            if (progress >= maxProgress - 10) {
                wrongWay = false;
                say("Agora está no sentido certo.");
                maxProgress = progress;
            } else if (now - lastWrongMsg > 60000) {
                lastWrongMsg = now;
                say("Continua no sentido contrário do percurso. Dê meia volta.");
            }
        }
        if (wrongWay) { nextLine = "Sentido contrário - dê meia volta"; return; }

        // viragens
        Route.Event next = null;
        for (int i = 0; i < route.events.size(); i++) {
            Route.Event e = route.events.get(i);
            if (e.now) {
                if (!e.straight && progress > e.d + 15) {
                    e.straight = true;
                    straightMessage(false);
                }
                continue;
            }
            double x = e.d - progress;
            if (x < -5) {
                if (x > -30) { say(cap(nowPhrase(e)) + "."); lastReminder = progress; }
                e.now = e.near = e.far = true;
                e.straight = x > -30 ? false : true;
                continue;
            }
            if (next == null) next = e;
            if (e != next) break;
            if (x <= dNow) {
                e.now = e.near = e.far = true;
                lastReminder = progress;
                String s = nowPhrase(e);
                if (i + 1 < route.events.size()) {
                    Route.Event n2 = route.events.get(i + 1);
                    if (n2.d - e.d <= 50) {
                        s += " e logo a seguir, " + shortPhrase(n2);
                        n2.far = n2.near = true;
                    }
                }
                say(cap(s) + ".");
            } else if (x <= dNear && !e.near) {
                e.near = e.far = true;
                say("Daqui a " + fmt(round(x, 10)) + ", " + phrase(e) + ".");
            } else if (x <= dFar && x > dNear + 60 && !e.far) {
                e.far = true;
                say("Daqui a " + fmt(x) + ", " + phrase(e) + ".");
            }
        }

        // subidas e descidas
        for (Route.Climb c : route.climbs) {
            if (c.said) continue;
            double x = c.start - progress;
            if (x <= 40 && c.end > progress + 20) {
                c.said = true;
                double len = c.end - Math.max(progress, c.start);
                String g = Math.round(Math.abs(c.grade)) + " por cento";
                if (c.up()) say("Subida nos próximos " + fmt(len) + ", inclinação de " + g + ".");
                else say((Math.abs(c.grade) >= 12 ? "Atenção, descida acentuada" : "Descida")
                        + " nos próximos " + fmt(len) + ", inclinação de " + g + ".");
            } else if (c.end <= progress) c.said = true;
        }

        // lembrete nas retas longas
        double gap = (next == null ? route.length() : next.d) - progress;
        if (gap > 700 && progress - lastReminder >= 1000) {
            lastReminder = progress;
            say("Continue em frente. " + (next == null
                    ? "Faltam " + fmt(gap) + " para o fim."
                    : "Próxima indicação daqui a " + fmt(gap) + "."));
        }

        nextLine = next == null
                ? "Em frente até ao fim - " + fmtShort(gap)
                : cap(shortPhrase(next)) + " - " + fmtShort(next.d - progress);
    }

    private void straightMessage(boolean atStart) {
        Route.Event next = nextEvent();
        double gap = (next == null ? route.length() : next.d) - progress;
        lastReminder = progress;
        if (gap > 180) {
            if (next == null) say("Siga em frente durante " + fmt(gap) + ", até ao fim do percurso.");
            else say("Siga em frente durante " + fmt(gap) + ".");
        } else if (atStart && next != null && gap > 60) {
            next.far = true;
            say("Daqui a " + fmt(gap) + ", " + phrase(next) + ".");
        }
    }

    private Route.Event nextEvent() {
        for (Route.Event e : route.events) if (!e.now && e.d > progress - 5) return e;
        return null;
    }

    // ------------------------------------------------------------ fora do percurso

    private void offMessage(long now, Track.Proj glob, boolean repeat) {
        lastOffMsg = now;
        Route.Junction J = route.lastJunctionBefore(lastOnProgress + 5);
        double tLat, tLon, dist;
        String what;
        if (J != null) {
            tLat = J.lat; tLon = J.lon;
            what = "até ao último cruzamento";
        } else {
            int i = t.indexAt(lastOnProgress);
            tLat = t.lat[i]; tLon = t.lon[i];
            what = "até ao ponto onde saiu do percurso";
        }
        dist = Geo.dist(lat, lon, tLat, tLon);
        StringBuilder s = new StringBuilder();
        s.append(repeat ? "Continua fora do percurso. " : "Está no percurso errado. ");
        if (dist <= 2 * glob.cross + 150) {
            s.append("Volte atrás ").append(what).append(", a cerca de ").append(fmt(dist))
             .append(", ").append(dirTo(tLat, tLon)).append(".");
        } else {
            dist = glob.cross;
            s.append("O percurso está a cerca de ").append(fmt(dist)).append(", ")
             .append(dirTo(glob.lat, glob.lon)).append(".");
        }
        if (repeat && lastOffDist > 0 && dist > lastOffDist + 20) s.append(" Está a afastar-se.");
        lastOffDist = dist;
        say(s.toString());
        updateOffLine(glob);
    }

    private void updateOffLine(Track.Proj glob) {
        nextLine = "Fora do percurso - trilho a " + fmtShort(glob.cross);
    }

    // ------------------------------------------------------------ resumo (botão)

    public String summary() {
        switch (state) {
            case WAITING: return "Ainda à espera do sinal de GPS.";
            case FINISHED: return "Chegou ao fim do percurso.";
            case APPROACH: {
                Track.Proj g = t.project(lat, lon);
                return "Ainda não está no percurso. O percurso está a " + fmt(g.cross) + ", " + dirTo(g.lat, g.lon) + ".";
            }
            case OFF: {
                Track.Proj g = t.project(lat, lon);
                return "Está fora do percurso. O percurso está a cerca de " + fmt(g.cross) + ", " + dirTo(g.lat, g.lon) + ".";
            }
            default:
        }
        StringBuilder s = new StringBuilder();
        if (wrongWay) s.append("Está a andar no sentido contrário do percurso. ");
        else s.append("Está no percurso. ");
        s.append("Já fez ").append(fmt(progress)).append(", faltam ").append(fmt(route.length() - progress)).append(". ");
        Route.Event n = nextEvent();
        if (n != null) {
            s.append("Próxima indicação: daqui a ").append(fmt(n.d - progress)).append(", ").append(phrase(n)).append(".");
        } else {
            s.append("Siga em frente até ao fim.");
        }
        for (Route.Climb c : route.climbs) {
            if (c.end > progress && c.start - progress < 300) {
                double x = c.start - progress;
                s.append(" ").append(c.up() ? "Subida" : "Descida");
                if (x > 20) s.append(" daqui a ").append(fmt(x));
                else s.append(" agora");
                s.append(", ").append(Math.round(Math.abs(c.grade))).append(" por cento.");
                break;
            }
        }
        return s.toString();
    }

    // ------------------------------------------------------------ frases

    private static final String[] ORD = {"próxima", "segunda", "terceira", "quarta"};

    /** Ex.: "vire na próxima à direita". */
    private String phrase(Route.Event e) {
        String lado = e.side > 0 ? "à direita" : "à esquerda";
        double a = Math.abs(e.angle);
        if (e.kind == Route.Kind.FORK) return "na bifurcação, mantenha-se " + lado;
        String ord = null;
        if (e.atJunction) {
            int c = route.junctionsWithSide(progress + 10, e.d - 8, e.side);
            if (c < ORD.length) ord = ORD[c];
        }
        if (a >= 135) return (ord != null ? "na " + ord + ", " : "") + "vire bem " + lado + ", quase para trás";
        if (a < 60) return (ord != null ? "na " + ord + ", " : "") + "vire ligeiramente " + lado;
        return ord != null ? "vire na " + ord + " " + lado : "vire " + lado;
    }

    private String nowPhrase(Route.Event e) {
        String lado = e.side > 0 ? "à direita" : "à esquerda";
        double a = Math.abs(e.angle);
        if (e.kind == Route.Kind.FORK) return "mantenha-se " + lado;
        if (a >= 135) return "vire agora bem " + lado + ", quase para trás";
        if (a < 60) return "vire agora ligeiramente " + lado;
        return "vire agora " + lado;
    }

    private String shortPhrase(Route.Event e) {
        String lado = e.side > 0 ? "à direita" : "à esquerda";
        if (e.kind == Route.Kind.FORK) return "mantenha-se " + lado;
        double a = Math.abs(e.angle);
        if (a < 60) return "ligeiramente " + lado;
        return "vire " + lado;
    }

    private String dirTo(double tLat, double tLon) {
        double b = Geo.bearing(lat, lon, tLat, tLon);
        if (Double.isNaN(heading)) return "para " + Geo.cardinal(b);
        double r = Geo.angleDiff(heading, b);
        double ar = Math.abs(r);
        if (ar < 35) return "à sua frente";
        if (ar > 145) return "atrás de si";
        return r > 0 ? "à sua direita" : "à sua esquerda";
    }

    private void say(String s) { sp.say(s); }

    private static String cap(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static double round(double v, double step) { return Math.max(step, Math.round(v / step) * step); }

    /** Distância falada: "40 metros", "350 metros", "1,2 quilómetros". */
    public static String fmt(double m) {
        if (m < 15) return "poucos metros";
        if (m < 100) return (long) round(m, 10) + " metros";
        if (m < 950) return (long) round(m, 50) + " metros";
        double km = Math.round(m / 100.0) / 10.0;
        if (m >= 10000) km = Math.round(m / 1000.0);
        if (km == 1.0) return "1 quilómetro";
        String s = (km == Math.floor(km)) ? String.valueOf((long) km) : String.format(Locale.ROOT, "%.1f", km).replace('.', ',');
        return s + " quilómetros";
    }

    /** Distância curta para o ecrã: "350 m", "1,2 km". */
    public static String fmtShort(double m) {
        if (m < 1000) return Math.round(m) + " m";
        return String.format(Locale.ROOT, "%.1f", m / 1000).replace('.', ',') + " km";
    }
}
