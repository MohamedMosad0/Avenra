import fs from "fs";
import path from "path";
import { fileURLToPath } from "url";
import crypto from "crypto";
import { generateToken, hashPassword, hashToken, verifyPassword } from "../utils/auth.js";
import { writeJsonAtomically } from "../utils/atomicJson.js";
import { AppError } from "../utils/error.js";
const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const legacyStorageDir = path.join(__dirname, "..", "data", "storage");
function getDefaultStorageDir() {
    if (process.env.AVENRA_AUTH_STORAGE_DIR) {
        return process.env.AVENRA_AUTH_STORAGE_DIR;
    }
    const stateRoot = process.env.LOCALAPPDATA
        || process.env.XDG_STATE_HOME
        || path.join(process.env.HOME || process.cwd(), ".local", "state");
    return path.join(stateRoot, "Avenra", "auth");
}
const EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const SESSION_EXPIRY_DAYS = 30;
const MINIMUM_PASSWORD_LENGTH = 10;
const MAX_SIGN_IN_FAILURES = 5;
const SIGN_IN_WINDOW_MS = 15 * 60 * 1000;
const MAX_SIGN_IN_ATTEMPT_ENTRIES = 10_000;
const DEFAULT_DEMO_EMAIL = "demo@avenra.app";
// Public fallback for the built-in demo account; deployments can override it with AVENRA_DEMO_PASSWORD.
const DEFAULT_DEMO_PASSWORD = "AvenraDemo2026!";
export class AuthService {
    customStorageDir;
    users = new Map(); // id -> UserRecord
    emailIndex = new Map(); // normalized email -> id
    sessions = new Map(); // token hash -> AuthSession
    signInAttempts = new Map();
    isLoaded = false;
    userStoreQuarantined = false;
    constructor(customStorageDir) {
        this.customStorageDir = customStorageDir;
        this.initializeStorage();
    }
    getStoragePaths() {
        const dir = this.customStorageDir || getDefaultStorageDir();
        return {
            dir,
            users: path.join(dir, "users.json"),
            sessions: path.join(dir, "sessions.json")
        };
    }
    initializeStorage() {
        if (this.isLoaded)
            return;
        const paths = this.getStoragePaths();
        try {
            if (!fs.existsSync(paths.dir))
                fs.mkdirSync(paths.dir, { recursive: true });
            this.migrateLegacyUsers(paths);
        }
        catch (error) {
            console.error("[AuthService] Failed to prepare auth storage directory or migrate legacy files.", error);
        }
        if (fs.existsSync(paths.users))
            this.loadUsers(paths.users);
        try {
            if (fs.existsSync(paths.sessions)) {
                const raw = fs.readFileSync(paths.sessions, "utf-8");
                const list = JSON.parse(raw);
                for (const s of list) {
                    if (s.tokenHash) {
                        this.sessions.set(s.tokenHash, s);
                    }
                }
            }
        }
        catch (error) {
            console.error("[AuthService] Error loading auth session file.", error);
        }
        try {
            if (this.pruneExpiredSessions())
                this.persistSessions();
        }
        catch (error) {
            console.error("[AuthService] Failed to persist pruned auth sessions.", error);
        }
        this.isLoaded = true;
        this.seedDemoUser();
        let writable = false;
        try {
            if (fs.statSync(paths.dir).isDirectory()) {
                fs.accessSync(paths.dir, fs.constants.W_OK);
                writable = !this.userStoreQuarantined;
            }
        }
        catch {
            writable = false;
        }
        console.info("[AuthService] Storage initialized", {
            directory: paths.dir,
            writable,
            usersLoaded: this.users.size - (this.demoSeeded ? 1 : 0),
        });
    }
    demoSeeded = false;
    loadUsers(usersPath) {
        try {
            const raw = fs.readFileSync(usersPath, "utf-8");
            const list = JSON.parse(raw);
            for (const user of list) {
                this.users.set(user.id, user);
                this.emailIndex.set(user.email.toLowerCase(), user.id);
            }
        }
        catch (error) {
            this.users.clear();
            this.emailIndex.clear();
            console.error("[AuthService] User store could not be read or parsed; preserving a quarantined copy.");
            try {
                const quarantinePath = this.getCorruptUsersPath(usersPath);
                fs.renameSync(usersPath, quarantinePath);
            }
            catch (renameError) {
                this.userStoreQuarantined = true;
                console.error("[AuthService] Failed to quarantine unreadable user store; user-store writes are disabled.", renameError);
            }
            if (error instanceof SyntaxError) {
                console.error("[AuthService] users.json contains invalid JSON.");
            }
        }
    }
    getCorruptUsersPath(usersPath) {
        const basePath = `${usersPath}.corrupt.${Date.now()}`;
        let candidate = basePath;
        let suffix = 1;
        while (fs.existsSync(candidate)) {
            candidate = `${basePath}.${suffix}`;
            suffix += 1;
        }
        return candidate;
    }
    seedDemoUser() {
        const email = (process.env.AVENRA_DEMO_EMAIL || DEFAULT_DEMO_EMAIL).trim().toLowerCase();
        const password = process.env.AVENRA_DEMO_PASSWORD || DEFAULT_DEMO_PASSWORD;
        if (this.emailIndex.has(email))
            return;
        const now = new Date().toISOString();
        const user = {
            id: "usr_" + crypto.randomBytes(12).toString("hex"),
            fullName: "Avenra Demo",
            email,
            passwordHash: hashPassword(password),
            mobileNumber: "",
            address: "",
            createdAt: now,
        };
        this.users.set(user.id, user);
        this.emailIndex.set(email, user.id);
        this.demoSeeded = true;
        try {
            this.persistUsers();
        }
        catch {
            console.warn("[AuthService] Demo user persistence failed; keeping the seeded account in memory for this process.");
        }
    }
    migrateLegacyUsers(paths) {
        if (this.customStorageDir || !fs.existsSync(legacyStorageDir)) {
            return;
        }
        const legacyUsersFile = path.join(legacyStorageDir, "users.json");
        const legacySessionsFile = path.join(legacyStorageDir, "sessions.json");
        if (!fs.existsSync(paths.users) && fs.existsSync(legacyUsersFile)) {
            fs.copyFileSync(legacyUsersFile, paths.users);
        }
        // Legacy sessions contained plaintext bearer tokens. Do not migrate them.
        if (fs.existsSync(legacySessionsFile)) {
            fs.rmSync(legacySessionsFile);
        }
        if (fs.existsSync(legacyUsersFile) && fs.existsSync(paths.users)) {
            fs.rmSync(legacyUsersFile);
        }
        if (fs.existsSync(legacyStorageDir) && fs.readdirSync(legacyStorageDir).length === 0) {
            fs.rmdirSync(legacyStorageDir);
        }
    }
    persistUsers() {
        const paths = this.getStoragePaths();
        try {
            if (this.userStoreQuarantined) {
                throw new Error("User store is quarantined because its corrupt copy could not be preserved.");
            }
            if (!fs.existsSync(paths.dir)) {
                fs.mkdirSync(paths.dir, { recursive: true });
            }
            const data = Array.from(this.users.values());
            writeJsonAtomically(paths.users, data);
        }
        catch (error) {
            console.error("[AuthService] Failed to persist users:", error);
            throw error;
        }
    }
    persistSessions() {
        const paths = this.getStoragePaths();
        try {
            if (!fs.existsSync(paths.dir)) {
                fs.mkdirSync(paths.dir, { recursive: true });
            }
            const data = Array.from(this.sessions.values());
            writeJsonAtomically(paths.sessions, data);
        }
        catch (error) {
            console.error("[AuthService] Failed to persist sessions:", error);
            throw error;
        }
    }
    signUp(request) {
        if (!request ||
            typeof request.fullName !== "string" ||
            typeof request.email !== "string" ||
            typeof request.password !== "string") {
            throw new AppError(400, "VALIDATION_ERROR", "Full name, email, and password must be valid strings.");
        }
        if (request.mobileNumber !== undefined && request.mobileNumber !== null && typeof request.mobileNumber !== "string") {
            throw new AppError(400, "VALIDATION_ERROR", "Mobile number must be a string.");
        }
        if (request.address !== undefined && request.address !== null && typeof request.address !== "string") {
            throw new AppError(400, "VALIDATION_ERROR", "Address must be a string.");
        }
        const fullName = request.fullName.trim();
        const email = request.email.trim().toLowerCase();
        const password = request.password;
        const mobileNumber = request.mobileNumber?.trim() || "";
        const address = request.address?.trim() || "";
        if (!fullName || fullName.length < 2) {
            throw new AppError(400, "VALIDATION_ERROR", "Full name must be at least 2 characters.");
        }
        if (!email || !EMAIL_REGEX.test(email)) {
            throw new AppError(400, "VALIDATION_ERROR", "A valid email address is required.");
        }
        if (!password || password.length < MINIMUM_PASSWORD_LENGTH) {
            throw new AppError(400, "VALIDATION_ERROR", `Password must be at least ${MINIMUM_PASSWORD_LENGTH} characters.`);
        }
        if (this.emailIndex.has(email)) {
            throw new AppError(409, "EMAIL_ALREADY_EXISTS", "An account with this email already exists.");
        }
        const userId = "usr_" + crypto.randomBytes(12).toString("hex");
        const passwordHash = hashPassword(password);
        const now = new Date().toISOString();
        const userRecord = {
            id: userId,
            fullName,
            email,
            passwordHash,
            mobileNumber,
            address,
            createdAt: now
        };
        this.users.set(userId, userRecord);
        this.emailIndex.set(email, userId);
        try {
            this.persistUsers();
        }
        catch {
            this.users.delete(userId);
            this.emailIndex.delete(email);
            throw new AppError(503, "SERVICE_UNAVAILABLE", "Account could not be saved. Please try again.");
        }
        let token;
        try {
            token = this.createSession(userId);
        }
        catch {
            throw new AppError(503, "SERVICE_UNAVAILABLE", "Account session could not be saved. Please try again.");
        }
        return {
            user: this.toPublicUser(userRecord),
            token
        };
    }
    signIn(request, clientAddress = "unknown") {
        if (!request ||
            typeof request.email !== "string" ||
            typeof request.password !== "string") {
            throw new AppError(400, "VALIDATION_ERROR", "Email and password are required.");
        }
        const email = request.email.trim().toLowerCase();
        const password = request.password;
        if (!email || !password) {
            throw new AppError(400, "VALIDATION_ERROR", "Email and password are required.");
        }
        this.pruneSignInAttempts();
        const attemptKey = `${clientAddress}:${email}`;
        this.ensureSignInAllowed(attemptKey);
        const userId = this.emailIndex.get(email);
        if (!userId) {
            this.recordFailedSignIn(attemptKey);
            throw this.invalidCredentialsError();
        }
        const userRecord = this.users.get(userId);
        if (!userRecord || !verifyPassword(password, userRecord.passwordHash)) {
            this.recordFailedSignIn(attemptKey);
            throw this.invalidCredentialsError();
        }
        this.signInAttempts.delete(attemptKey);
        const token = this.createSession(userId);
        return {
            user: this.toPublicUser(userRecord),
            token
        };
    }
    getUserByToken(token) {
        if (!token)
            return null;
        if (this.pruneExpiredSessions()) {
            this.persistSessions();
        }
        const tokenHash = hashToken(token);
        const session = this.sessions.get(tokenHash);
        if (!session)
            return null;
        if (new Date(session.expiresAt) < new Date()) {
            this.sessions.delete(tokenHash);
            this.persistSessions();
            return null;
        }
        const userRecord = this.users.get(session.userId);
        return userRecord ? this.toPublicUser(userRecord) : null;
    }
    revokeToken(token) {
        const pruned = this.pruneExpiredSessions();
        const revoked = this.sessions.delete(hashToken(token));
        if (pruned || revoked)
            this.persistSessions();
    }
    pruneExpiredSessions() {
        const now = Date.now();
        let changed = false;
        for (const [tokenHash, session] of this.sessions) {
            if (new Date(session.expiresAt).getTime() <= now) {
                this.sessions.delete(tokenHash);
                changed = true;
            }
        }
        return changed;
    }
    pruneSignInAttempts() {
        const now = Date.now();
        for (const [attemptKey, attempt] of this.signInAttempts) {
            if (now - attempt.windowStartedAt >= SIGN_IN_WINDOW_MS) {
                this.signInAttempts.delete(attemptKey);
            }
        }
        if (this.signInAttempts.size <= MAX_SIGN_IN_ATTEMPT_ENTRIES)
            return;
        const oldestAttempts = Array.from(this.signInAttempts.entries())
            .sort(([, left], [, right]) => left.windowStartedAt - right.windowStartedAt)
            .slice(0, this.signInAttempts.size - MAX_SIGN_IN_ATTEMPT_ENTRIES);
        for (const [attemptKey] of oldestAttempts) {
            this.signInAttempts.delete(attemptKey);
        }
    }
    ensureSignInAllowed(attemptKey) {
        const attempt = this.signInAttempts.get(attemptKey);
        if (!attempt)
            return;
        const now = Date.now();
        if (attempt.blockedUntil && attempt.blockedUntil > now) {
            throw this.invalidCredentialsError();
        }
        if (now - attempt.windowStartedAt >= SIGN_IN_WINDOW_MS) {
            this.signInAttempts.delete(attemptKey);
        }
    }
    recordFailedSignIn(attemptKey) {
        const now = Date.now();
        const existing = this.signInAttempts.get(attemptKey);
        const attempt = !existing || now - existing.windowStartedAt >= SIGN_IN_WINDOW_MS
            ? { failureCount: 0, windowStartedAt: now }
            : existing;
        attempt.failureCount += 1;
        if (attempt.failureCount >= MAX_SIGN_IN_FAILURES) {
            attempt.blockedUntil = now + SIGN_IN_WINDOW_MS;
        }
        this.signInAttempts.set(attemptKey, attempt);
        this.pruneSignInAttempts();
    }
    invalidCredentialsError() {
        return new AppError(401, "INVALID_CREDENTIALS", "Invalid email or password.");
    }
    getUserById(userId) {
        const userRecord = this.users.get(userId);
        return userRecord ? this.toPublicUser(userRecord) : null;
    }
    createSession(userId) {
        this.pruneExpiredSessions();
        const token = generateToken();
        const now = new Date();
        const expiresAt = new Date(now.getTime() + SESSION_EXPIRY_DAYS * 24 * 60 * 60 * 1000).toISOString();
        const session = {
            tokenHash: hashToken(token),
            userId,
            createdAt: now.toISOString(),
            expiresAt
        };
        this.sessions.set(session.tokenHash, session);
        try {
            this.persistSessions();
        }
        catch (error) {
            this.sessions.delete(session.tokenHash);
            throw error;
        }
        return token;
    }
    toPublicUser(record) {
        return {
            id: record.id,
            fullName: record.fullName,
            email: record.email,
            mobileNumber: record.mobileNumber,
            address: record.address,
            createdAt: record.createdAt
        };
    }
}
export const authService = new AuthService();
