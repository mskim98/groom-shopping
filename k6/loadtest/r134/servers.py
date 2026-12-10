#!/usr/bin/env python3
"""백엔드 N대(3..10) 덧씌우기 만들기(Ruling R134-38 · 39 · 44) - 사용: servers.py <N>   stack.py 가 R134_SERVERS=N 이면 부른다
루트 compose 는 백엔드가 3대까지라, 합쳐진 backend1 정의(docker compose config)를 backend2..N 으로 복사해 out/compose.n<N>.yml 에 쓴다 - 값에 .env 의 비밀번호가 풀려 있으므로 out/ 밖에 두지 않는다
복사본은 이름 있는 스트림 볼륨을 쓰지 않는다(상품 상세 부하는 Streams 상태를 쓰지 않음). 서버마다 -Xmx(R134_XMX, 기본 1g; 8대·6대 때는 512m, 4대는 R134-59 부터 1g) · Hikari 풀 100 // N(8대 = 12 · 총 96, Ruling R134-44. 2대 x 50 = 100 에 맞춤) · cpuset 은 backend1 과 같은 0-4
nginx 는 N대 라운드 로빈 설정(out/nginx.n<N>.conf)을 같은 자리에 마운트한다"""
import json
import os
import re
import sys

from stack import *


def generate(n, env_file, image, **env):
    # 회차의 설정(env)까지 넣고 풀어야 한다 - 빠지면 풀린 값에 기본값이 박혀 덮어쓰지 못한다
    base = json.loads(sh('. k6/loadtest/env.sh && $DC config --format json backend1', BACKEND_IMAGE=image, R134_ENV_FILE=env_file, **env))['services']['backend1']
    base.pop('depends_on', None)
    # 이름 있는 스트림 볼륨만 뺀다 - JWT 키 같은 바인드 마운트는 서버마다 필요
    base['volumes'] = [v for v in base.get('volumes', []) if v['type'] == 'bind']
    base['environment'].update({'JAVA_TOOL_OPTIONS': os.environ.get('R134_XMX', '-Xmx1g'), 'SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE': str(100 // n)})
    conf = open(os.path.join(ROOT, 'nginx/nginx.loadtest.conf')).read()
    servers = ''.join(f'    server backend{i}:8080;\n' for i in range(1, n + 1))
    conf, count = re.subn(r'(    server backend\d+:8080;\n)+', servers, conf)
    assert count == 1, 'nginx upstream 을 찾지 못함'
    nginx_conf = os.path.join(OUT, f'nginx.n{n}.conf')
    open(nginx_conf, 'w').write(conf)
    services = {f'backend{i}': base for i in range(1, n + 1)}
    services['nginx'] = {'volumes': [f'{nginx_conf}:/etc/nginx/nginx.conf:ro']}
    path = os.path.join(OUT, f'compose.n{n}.yml')
    with open(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), 'w') as f:
        # backend1 · 2 의 이름 있는 볼륨은 합칠 때 남는다 - 그대로 둔다
        json.dump({'services': services}, f)
    return path


if __name__ == '__main__':
    print(generate(int(sys.argv[1]), '/dev/null', 'groom-backend:after-q30'))
